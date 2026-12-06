"""Coordinator, router, power, text and NL pipeline against the in-memory FakeTV."""
from __future__ import annotations

import asyncio

import pytest

from remotetv.core.power import POWER_ON_FAILED
from _brain_util import Rec, send, start_hub
from remotetv.core.clock import hub_ms
from remotetv.core.fakes import FakeExecutor, FakeTV, ScriptedPlanner
from remotetv.interfaces import ToolCall

pytestmark = pytest.mark.asyncio


async def wait_for(pred, timeout=3.0):
    t = 0.0
    while not pred():
        await asyncio.sleep(0.02)
        t += 0.02
        if t > timeout:
            raise AssertionError("condition not met")


# ---- Tier 0 ---------------------------------------------------------------------------
async def test_key_tap_result_and_replay(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.key", {"key": "volume_up", "action": "tap"}, mid="K1")
    r = s.last("cmd.result")
    assert r["status"] == "sent_unverified" and r["channel"] == "samsung_ws"
    assert "timings_ms" in r and tv.keys == ["KEY_VOLUP"]
    # Same id again: stored result, nothing executed (4.6 request-ID replay).
    await send(hub, s, "cmd.key", {"key": "volume_up", "action": "tap"}, mid="K1")
    assert tv.keys == ["KEY_VOLUP"] and len(s.of("cmd.result")) == 2
    await hub.stop()


async def test_ttl_expired(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.key", {"key": "mute"}, mid="old", sent_hub_ms=hub_ms() - 3000, ttl_ms=1500)
    e = s.last("error")
    assert e["code"] == "E_EXPIRED" and tv.keys == []
    await hub.stop()


async def test_unknown_type_and_key(tmp_path):
    hub = await start_hub(tmp_path)
    s = Rec()
    await send(hub, s, "bogus.thing")
    assert s.last("error")["code"] == "E_BAD_REQUEST"
    await send(hub, s, "cmd.key", {"key": "KEY_NOPE"})
    assert s.last("error")["code"] == "E_BAD_REQUEST"
    await hub.stop()


async def test_hold_repeats_with_credits_and_up(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.key", {"key": "down", "action": "down", "hold_id": "h1"}, mid="d1")
    assert s.last("cmd.result")["status"] == "sent_unverified"
    for _ in range(6):
        await asyncio.sleep(0.04)
        await send(hub, s, "cmd.key", {"key": "down", "action": "hold", "hold_id": "h1"})
    await send(hub, s, "cmd.key", {"key": "down", "action": "up", "hold_id": "h1"}, mid="u1")
    n = len(tv.keys)
    assert n >= 3, tv.keys
    await asyncio.sleep(0.15)
    assert len(tv.keys) == n, "up must stop at once"
    assert s.last("cmd.result")["data"]["taps"] == n
    await hub.stop()


async def test_hold_stalled_link_costs_at_most_two(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.key", {"key": "volume_up", "action": "down", "hold_id": "h2"})
    await asyncio.sleep(0.8)   # no refreshes: credits from `down` only
    assert len(tv.keys) <= 3, tv.keys
    await hub.stop()


async def test_keys_fall_back_to_hid_only_when_provably_undelivered(tmp_path):
    tv = FakeTV()
    tv.fail_keys = True
    ex = FakeExecutor()
    hub = await start_hub(tmp_path, tv, executor=ex, exec_caps=ex.caps)
    s = Rec()
    await send(hub, s, "cmd.key", {"key": "up"})
    r = s.last("cmd.result")
    assert r["channel"] == "hid" and ("hid.key", {"iface": "kbd", "usage": 82, "mods": 0, "action": "tap"}) in ex.calls
    # Ambiguous executor failure is never resent elsewhere.
    ex.fail["hid.key"] = "E_USB_TIMEOUT"
    hub.state.health.down_until.clear()
    await send(hub, s, "cmd.key", {"key": "down"})
    r = s.last("cmd.result")
    assert r["status"] == "sent_unverified" and "not resent" in r["detail"]
    await hub.stop()


# ---- tools ---------------------------------------------------------------------------
async def test_set_volume_verified_and_unsupported_for_soundbar(tmp_path):
    tv = FakeTV(volume=10)
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "set_volume", "args": {"level": 22}})
    r = s.last("cmd.result")
    assert r["status"] == "verified" and r["channel"] == "upnp" and tv.volume == 22
    await hub.stop()
    hub2 = await start_hub(tmp_path, FakeTV(), profile={"audio_output": "other", "key_interval_ms": 0})
    s2 = Rec()
    await send(hub2, s2, "cmd.tool", {"tool": "set_volume", "args": {"level": 22}})
    assert s2.last("cmd.result")["status"] == "unsupported"
    await hub2.stop()


async def test_set_volume_falls_back_to_read_then_step(tmp_path):
    tv = FakeTV(volume=10)
    real_set = tv.set_volume

    async def broken(level):
        r = await real_set(level)
        r.status = r.status.__class__("failed")
        tv.volume = 10
        return r
    tv.set_volume = broken
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "set_volume", "args": {"level": 13}})
    r = s.last("cmd.result")
    assert r["status"] == "verified" and tv.keys == ["KEY_VOLUP"] * 3
    await hub.stop()


async def test_mute_setter_and_launch_and_unknown_app(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "mute", "args": {"on": True}})
    assert s.last("cmd.result")["status"] == "verified" and tv.muted
    await send(hub, s, "cmd.tool", {"tool": "launch_app", "args": {"app": "Netflix"}})
    r = s.last("cmd.result")
    assert r["status"] == "verified" and tv.app == "3201907018807"
    await send(hub, s, "cmd.tool", {"tool": "launch_app", "args": {"app": "Nonexistent Thing"}})
    assert s.last("error")["code"] == "E_NOT_FOUND"
    await send(hub, s, "cmd.tool", {"tool": "list_apps", "args": {}})
    assert any(a["name"] == "YouTube" for a in s.last("cmd.result")["data"]["apps"])
    await hub.stop()


async def test_launch_content_is_a_deep_link_only_from_direct_calls(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "launch_app", "args": {"app": "YouTube", "content": "v=abc123"}})
    assert s.last("cmd.result")["status"] == "verified" and tv.meta_tags == ["v=abc123"]
    await send(hub, s, "cmd.tool", {"tool": "launch_app", "args": {"app": "YouTube", "content": None}})
    assert tv.meta_tags[-1] is None
    await send(hub, s, "cmd.tool", {"tool": "launch_app", "args": {"app": "YouTube", "content": "a\nb"}})
    assert s.last("error")["code"] == "E_BAD_REQUEST" and len(tv.meta_tags) == 2

    from remotetv.core.validator import validate
    for origin in ("tier1", "tier2"):                                 # Tier 1 and the AI never deep-link
        v = validate([ToolCall("launch_app", {"app": "YouTube", "content": "v=abc123"})], origin=origin, text="",
                     catalog=hub.coordinator.catalog, current_volume=None, power="on")
        assert v.ok and v.calls[0].args["content"] is None
    await hub.stop()


async def test_switch_input_key_and_source_list(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "switch_input", "args": {"source": "PlayStation"}})
    r = s.last("cmd.result")
    assert r["status"] == "sent_unverified" and tv.keys[-1] == "KEY_HDMI1"
    await send(hub, s, "cmd.tool", {"tool": "switch_input", "args": {"source": "Cable box"}})
    assert tv.keys[-1] == "KEY_SOURCE" and "source list" in s.last("cmd.result")["detail"]
    await hub.stop()


# ---- power ---------------------------------------------------------------------------
async def test_power_on_from_standby_via_wol(tmp_path):
    tv = FakeTV(power="standby", wake_delay_s=0.2)
    hub = await start_hub(tmp_path, tv, profile={"landing": "home", "key_interval_ms": 0,
                                                  "wake": {"evidence_timeout_ms": 2000, "ws_wait_ms": 1000,
                                                           "ui_ready_ms": 10, "poll_ms": 50}})
    s = Rec()
    await send(hub, s, "cmd.key", {"key": "power_on"})
    r = s.last("cmd.result")
    assert r["status"] == "verified", r
    assert tv.wol_count >= 1 and tv.power == "on" and tv.keys == ["KEY_HOME"]
    # Already on: no wake signal sent again.
    await send(hub, s, "cmd.key", {"key": "power_on"})
    assert s.last("cmd.result")["detail"] == "TV is already on" and tv.wol_count == 1
    await hub.stop()


async def test_power_on_fails_honestly(tmp_path):
    tv = FakeTV(power="standby", wol_ignored=True)          # deep standby, Power On with Mobile off
    hub = await start_hub(tmp_path, tv, profile={"key_interval_ms": 0, "wake": {"evidence_timeout_ms": 300, "poll_ms": 50,
                                                                                "ws_wait_ms": 100, "ui_ready_ms": 0}})
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "on"}})
    r = s.last("cmd.result")
    assert r["status"] == "failed" and r["detail"] == POWER_ON_FAILED, r
    assert r["detail"].startswith("The TV didn't turn on. Use its remote this time.")
    assert "Settings > General > Network > Expert Settings" in r["detail"]
    assert r["data"]["hint"] == "power_on_with_mobile" and r["data"]["sent"] == ["wol"]
    assert "KEY_POWER" not in tv.keys                       # REST didn't answer: never the toggle
    await hub.stop()


async def test_power_on_from_network_standby_sends_key_power_then_wol(tmp_path):
    """2020 TU7000: for ~2 min after off, REST says PowerState "standby" and the WebSocket still
    takes keys. KEY_POWER turns it on even with WoL ignored; the WoL burst still follows."""
    tv = FakeTV(power="standby", net_standby=True, wol_ignored=True, wake_delay_s=0.1)
    hub = await start_hub(tmp_path, tv, profile={"landing": "leave", "key_interval_ms": 0,
                                                  "wake": {"evidence_timeout_ms": 2000, "ws_wait_ms": 500,
                                                           "ui_ready_ms": 10, "poll_ms": 50}})
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "on"}})
    r = s.last("cmd.result")
    assert r["status"] == "verified" and r["channel"] == "samsung_ws", r
    assert r["data"]["sent"] == ["samsung_ws", "wol"] and tv.power == "on"
    assert tv.keys == ["KEY_POWER"] and tv.wol_count == 1
    await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "on"}})   # on now: no toggle
    assert s.last("cmd.result")["detail"] == "TV is already on" and tv.keys == ["KEY_POWER"]
    await hub.stop()


async def test_power_on_deep_standby_is_wol_only(tmp_path):
    tv = FakeTV(power="standby", wake_delay_s=0.1)          # REST unreachable: no KEY_POWER
    hub = await start_hub(tmp_path, tv, profile={"landing": "leave", "key_interval_ms": 0,
                                                  "wake": {"evidence_timeout_ms": 2000, "ws_wait_ms": 500,
                                                           "ui_ready_ms": 10, "poll_ms": 50}})
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "on"}})
    r = s.last("cmd.result")
    assert r["status"] == "verified" and r["data"]["sent"] == ["wol"] and "KEY_POWER" not in tv.keys, r
    await hub.stop()


async def test_power_off_network_key_only_with_strong_evidence(tmp_path):
    tv = FakeTV(power="on")
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "off"}})
    assert s.last("cmd.result")["status"] == "sent_unverified" and tv.keys == ["KEY_POWER"]
    # Now off: the toggle needs a confirmation; "no" sends nothing.
    s2 = Rec(auto_answer="no", hub=hub)
    await send(hub, s2, "cmd.tool", {"tool": "power", "args": {"state": "off"}})
    assert s2.of("nl.confirm") and s2.last("cmd.result")["status"] == "cancelled"
    assert tv.keys == ["KEY_POWER"]
    await hub.stop()


async def test_power_with_executor_uses_cec(tmp_path):
    tv = FakeTV(power="on")
    ex = FakeExecutor()
    hub = await start_hub(tmp_path, tv, executor=ex, exec_caps=ex.caps)
    s = Rec()
    await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "off"}})
    assert ("cec.tx", {"to": 0, "opcode": 0x36, "params": []}) in ex.calls
    assert ex.calls[0][0] == "cec.claim" and tv.keys == []
    await hub.stop()


# ---- text ----------------------------------------------------------------------------
async def test_network_text_revisions(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "kbd.open")
    st = s.last("kbd.state")
    assert st["method"] == "network_text" and st["open"]
    k = st["kbd_session"]
    await send(hub, s, "cmd.text", {"kbd_session": k, "rev": 1, "text": "lo-fi"})
    await send(hub, s, "cmd.text", {"kbd_session": k, "rev": 2, "text": "lo-fi beats", "submit": True})
    await send(hub, s, "cmd.text", {"kbd_session": k, "rev": 1, "text": "stale"})
    res = s.of("cmd.result")
    assert [r["status"] for r in res] == ["sent_unverified", "sent_unverified", "cancelled"]
    assert res[1]["typed"] == 11 and res[2]["reason"] == "superseded"
    assert tv.texts == [("lo-fi", False), ("lo-fi beats", True)]
    await hub.stop()


async def test_hid_typing_diff(tmp_path):
    tv = FakeTV()
    ex = FakeExecutor()
    hub = await start_hub(tmp_path, tv, executor=ex, exec_caps=ex.caps)
    s = Rec()
    await send(hub, s, "kbd.open")
    k = s.last("kbd.state")
    assert k["method"] == "hid_typing"
    await send(hub, s, "cmd.text", {"kbd_session": k["kbd_session"], "rev": 1, "text": "Hi"})
    await send(hub, s, "cmd.text", {"kbd_session": k["kbd_session"], "rev": 2, "text": "Ho!"})
    seqs = [a["keys"] for op, a in ex.calls if op == "hid.seq"]
    assert seqs[0] == [[2, 11], [0, 12]]                 # Shift+h, i
    assert seqs[1] == [[0, 42], [0, 18], [2, 30]]        # Backspace, o, Shift+1
    await hub.stop()


# ---- NL -------------------------------------------------------------------------------
async def test_nl_tier1_flow_and_undo_again(tmp_path):
    tv = FakeTV(volume=10)
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "nl.request", {"utt": "u1", "text": "volume 20", "source": "speech"}, mid="n1")
    assert s.last("nl.route")["tier"] == 1
    assert s.last("nl.plan")["steps"][0]["summary"] == "Set volume to 20"
    res = s.last("nl.result")
    assert res["status"] == "verified" and tv.volume == 20 and res["undo"]["understood"] == "Set volume back to 10"
    await send(hub, s, "nl.request", {"utt": "u2", "text": "undo"})
    assert s.last("nl.result")["status"] == "verified" and tv.volume == 10
    await send(hub, s, "nl.request", {"utt": "u3", "text": "louder"})
    await send(hub, s, "nl.request", {"utt": "u4", "text": "again"})
    assert tv.volume == 12
    await hub.stop()


async def test_nl_loudness_guard_needs_confirmation(tmp_path):
    tv = FakeTV(volume=10)
    hub = await start_hub(tmp_path, tv)
    s = Rec(auto_answer="yes", hub=hub)
    await send(hub, s, "nl.request", {"utt": "u1", "text": "volume 80"})
    assert s.of("nl.confirm") and tv.volume == 80
    s2 = Rec(auto_answer="no", hub=hub)
    await send(hub, s2, "nl.request", {"utt": "u2", "text": "volume 90"})
    assert s2.last("nl.result")["status"] == "cancelled" and tv.volume == 80
    await hub.stop()


async def test_nl_tier2_planner_and_validation(tmp_path):
    tv = FakeTV()
    planner = ScriptedPlanner({
        "put on something to watch": [ToolCall("launch_app", {"app": "111299001912"})],
        "do something weird": [ToolCall("format_disk", {})],
        "press select for me": [ToolCall("press_keys", {"keys": ["KEY_ENTER"], "repeat": 1})],
        "navigate somewhere": [ToolCall("press_keys", {"keys": ["KEY_ENTER"], "repeat": 1})],
    })
    hub = await start_hub(tmp_path, tv, planner=planner)
    s = Rec(auto_answer="no", hub=hub)
    await send(hub, s, "nl.request", {"utt": "u1", "text": "put on something to watch"})
    assert s.last("nl.route")["tier"] == 2 and s.last("nl.result")["status"] == "verified"
    assert tv.app == "111299001912"
    await send(hub, s, "nl.request", {"utt": "u2", "text": "do something weird"})
    r = s.last("nl.result")
    assert r["status"] == "failed" and "safe action" in r["text"]
    # 6.11 rule 2: OK only if the user's words asked for it.
    await send(hub, s, "nl.request", {"utt": "u3", "text": "press select for me"})
    assert s.last("nl.result")["status"] == "sent_unverified" and tv.keys == ["KEY_ENTER"]
    await send(hub, s, "nl.request", {"utt": "u4", "text": "navigate somewhere"})
    assert s.last("nl.result")["status"] == "cancelled" and tv.keys == ["KEY_ENTER"]
    await hub.stop()


async def test_nl_no_planner_fails_closed(tmp_path):
    hub = await start_hub(tmp_path)
    s = Rec()
    await send(hub, s, "nl.request", {"utt": "u1", "text": "make the picture warmer"})
    r = s.last("nl.result")
    assert r["status"] == "failed" and s.last("nl.route")["tier"] == 2
    await hub.stop()


async def test_planner_error_and_timeout(tmp_path):
    class PlanningError(RuntimeError):
        def __init__(self, msg, status):
            super().__init__(msg)
            self.status = status
    from remotetv.interfaces import Status
    hub = await start_hub(tmp_path, planner=ScriptedPlanner(error=PlanningError("Nope, unsafe", Status.FAILED)))
    s = Rec()
    await send(hub, s, "nl.request", {"utt": "u1", "text": "something odd"})
    assert s.last("nl.result") == {**s.last("nl.result"), "status": "failed", "text": "Nope, unsafe"}
    await hub.stop()


async def test_preempt_cancels_running_sequence(tmp_path):
    tv = FakeTV()
    tv.key_delay_s = 0.05
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    t = asyncio.create_task(send(hub, s, "nl.request", {"utt": "u1", "text": "down 15"}))
    await wait_for(lambda: len(tv.keys) >= 2)
    other = Rec("dev_b", "Phone B")
    await send(hub, other, "cmd.key", {"key": "back"})
    await t
    r = s.last("nl.result")
    assert r["status"] == "cancelled" and r["reason"] == "preempted"
    assert tv.keys[-1] == "KEY_RETURN" and tv.keys.count("KEY_DOWN") < 15
    await hub.stop()


async def test_busy_when_one_running_and_one_waiting(tmp_path):
    planner = ScriptedPlanner({"slow": [ToolCall("get_state", {})]}, delay_s=0.3)
    hub = await start_hub(tmp_path, planner=planner)
    a, b, c = Rec("a"), Rec("b"), Rec("c")
    t1 = asyncio.create_task(send(hub, a, "nl.request", {"utt": "1", "text": "slow"}))
    await asyncio.sleep(0.05)
    t2 = asyncio.create_task(send(hub, b, "nl.request", {"utt": "2", "text": "slow"}))
    await asyncio.sleep(0.05)
    await send(hub, c, "nl.request", {"utt": "3", "text": "slow"})
    assert c.last("error")["code"] == "E_BUSY"
    await asyncio.gather(t1, t2)
    assert a.last("nl.result")["status"] == "verified" and b.last("nl.result")["status"] == "verified"
    await hub.stop()


async def test_nl_cancel_during_planning(tmp_path):
    planner = ScriptedPlanner({"slow": [ToolCall("get_state", {})]}, delay_s=1.0)
    hub = await start_hub(tmp_path, planner=planner)
    s = Rec()
    t = asyncio.create_task(send(hub, s, "nl.request", {"utt": "u1", "text": "slow"}))
    await asyncio.sleep(0.1)
    await send(hub, s, "nl.cancel", {"utt": "u1"})
    await t
    assert s.last("nl.result")["status"] == "cancelled"
    await hub.stop()


async def test_partials_then_final(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    await send(hub, s, "nl.request", {"utt": "u9", "text": "mu", "partial": True}, mid="p1")
    await send(hub, s, "nl.request", {"utt": "u9", "text": "mute", "partial": True}, mid="p2")
    assert not s.of("nl.result")
    await send(hub, s, "nl.final", {"utt": "u9", "text": "mute"})
    await wait_for(lambda: s.of("nl.result"))
    assert s.last("nl.result")["status"] == "verified" and tv.muted
    await hub.stop()


async def test_ai_confirmation_flow(tmp_path):
    tv = FakeTV()

    class ConfPlanner(ScriptedPlanner):
        def __init__(self):
            super().__init__()
            self.pending = {"c1": [ToolCall("launch_app", {"app": "3201907018807"})]}

        async def plan(self, text, state, apps):
            return [ToolCall("ask_user", {"question": "Open the store?", "options": ["Confirm", "Cancel"],
                                          "confirmation": {"id": "c1", "reasons": ["x"], "calls": []}})]

        def confirm(self, cid):
            return self.pending.pop(cid, None)
    hub = await start_hub(tmp_path, tv, planner=ConfPlanner())
    s = Rec(auto_answer="yes", hub=hub)
    await send(hub, s, "nl.request", {"utt": "u1", "text": "buy me a movie"})
    assert s.last("nl.confirm")["text"] == "Open the store?"
    assert s.last("nl.result")["status"] == "verified" and tv.app == "3201907018807"
    await hub.stop()


async def test_oneshot_and_quick(tmp_path):
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    r = await hub.coordinator.oneshot("dev_a", "A", {"id": "X1", "kind": "text", "text": "mute"})
    assert r["status"] == "verified" and tv.muted
    r = await hub.coordinator.oneshot("dev_a", "A", {"id": "X2", "kind": "key", "key": "home"})
    assert r["status"] == "sent_unverified"
    r = await hub.coordinator.oneshot("dev_a", "A", {"id": "X3", "kind": "text", "text": "volume 95"})
    assert r["status"] == "needs_confirmation"
    q = await hub.coordinator.quick("dev_a", "mute_toggle")
    assert q["status"] in ("verified", "sent_unverified") and q["state"]["mute"] is False
    await hub.stop()


async def test_state_broadcast(tmp_path):
    tv = FakeTV(volume=5)
    hub = await start_hub(tmp_path, tv)
    s = Rec()
    hub.coordinator.add_session(s)
    await send(hub, s, "cmd.tool", {"tool": "set_volume", "args": {"level": 30}})
    await wait_for(lambda: any(b["volume"]["value"] == 30 for b in s.of("state.update")))
    b = s.last("state.update")
    assert b["power"]["value"] == "on" and b["volume_mode"] == "absolute" and "age_ms" in b["volume"]
    await hub.stop()
