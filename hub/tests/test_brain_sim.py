"""End to end: hub (coordinator + router) -> real SamsungTVDriver (tv lane) -> simulator (sim/)."""
from __future__ import annotations

import asyncio

import pytest

from _brain_util import Rec, send, start_hub
from _tv_sim import sim_and_driver

pytestmark = pytest.mark.asyncio
YT = "111299001912"
NFLX = "3201907018807"


def keys(sim):
    return [e["key"] for e in sim.log if e["kind"] == "key"]


async def test_keys_volume_mute_apps(tmp_path):
    async with sim_and_driver() as (sim, drv):
        hub = await start_hub(tmp_path, drv)
        s = Rec()
        await send(hub, s, "cmd.key", {"key": "down", "action": "tap"})
        await send(hub, s, "cmd.key", {"key": "ok", "action": "tap"})
        await asyncio.sleep(0.2)
        assert keys(sim)[-2:] == ["KEY_DOWN", "KEY_ENTER"]
        await send(hub, s, "nl.request", {"utt": "u1", "text": "volume 25"})
        assert s.last("nl.result")["status"] == "verified" and sim.state.volume == 25
        await send(hub, s, "nl.request", {"utt": "u2", "text": "mute"})
        assert s.last("nl.result")["status"] == "verified" and sim.state.muted
        await send(hub, s, "nl.request", {"utt": "u3", "text": "open youtube"})
        r = s.last("nl.result")
        assert r["status"] == "verified", r
        assert sim.state.foreground == YT
        await send(hub, s, "cmd.tool", {"tool": "launch_app", "args": {"app": "Netflix"}})
        assert s.last("cmd.result")["status"] == "verified" and sim.state.foreground == NFLX
        await send(hub, s, "nl.request", {"utt": "u4", "text": "switch to hdmi 2"})
        await asyncio.sleep(0.2)
        assert s.last("nl.result")["status"] == "sent_unverified" and sim.state.source == "HDMI2"
        await hub.stop()


async def test_text_entry_network(tmp_path):
    async with sim_and_driver() as (sim, drv):
        hub = await start_hub(tmp_path, drv)
        s = Rec()
        await sim.set_ime(True)
        await asyncio.sleep(0.05)                 # the TV's imeStart reaches the driver
        await send(hub, s, "kbd.open")
        k = s.last("kbd.state")["kbd_session"]
        await send(hub, s, "cmd.text", {"kbd_session": k, "rev": 1, "text": "star"})
        await send(hub, s, "cmd.text", {"kbd_session": k, "rev": 2, "text": "star wars", "submit": True})
        assert s.last("cmd.result")["status"] in ("sent_unverified", "verified")
        await asyncio.sleep(0.2)
        assert sim.state.submitted == ["star wars"]
        await hub.stop()


async def test_power_off_then_on_with_wol(tmp_path):
    async with sim_and_driver(sim_kw={"wake_delay": 0.3}) as (sim, drv):
        hub = await start_hub(tmp_path, drv, profile={
            "key_interval_ms": 0, "landing": "home",
            "wake": {"evidence_timeout_ms": 6000, "ws_wait_ms": 4000, "ui_ready_ms": 50, "poll_ms": 100}})
        s = Rec(auto_answer="yes", hub=hub)
        await send(hub, s, "nl.request", {"utt": "u1", "text": "turn off the tv"})
        r = s.last("nl.result")
        assert r["status"] in ("sent_unverified", "verified"), r
        await asyncio.sleep(0.3)
        assert sim.state.power == "standby"
        await send(hub, s, "nl.request", {"utt": "u2", "text": "turn on the tv"})
        r = s.last("nl.result")
        assert r["status"] == "verified", r
        assert sim.state.power == "on"
        assert any(e["channel"] == "wol" and e.get("valid") for e in sim.log)
        await asyncio.sleep(0.3)
        assert keys(sim)[-1] == "KEY_HOME"     # landing
        await hub.stop()


async def test_power_on_from_network_standby_with_wol_ignored(tmp_path):
    """The owner's case: off with the remote, WoL does nothing ('Power On with Mobile' off), but
    within the network-standby minutes the hub turns it back on with KEY_POWER."""
    async with sim_and_driver(sim_kw={"wake_delay": 0.3, "net_standby": 5.0, "wol_ignored": True}) as (sim, drv):
        hub = await start_hub(tmp_path, drv, profile={
            "key_interval_ms": 0, "landing": "leave",
            "wake": {"evidence_timeout_ms": 6000, "ws_wait_ms": 4000, "ui_ready_ms": 50, "poll_ms": 100}})
        s = Rec(hub=hub)
        await drv.send_key("KEY_POWER")                           # off with the TV's own power key
        await asyncio.sleep(0.4)
        assert sim.state.power == "standby"
        await hub.poller.refresh()
        await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "on"}})
        r = s.last("cmd.result")
        assert r["status"] == "verified" and r["channel"] == "samsung_ws", r
        assert r["data"]["sent"][0] == "samsung_ws" and "wol" in r["data"]["sent"]
        assert sim.state.power == "on"
        await hub.stop()


async def test_power_on_from_deep_standby_with_wol_ignored_fails_honestly(tmp_path):
    from remotetv.core.power import POWER_ON_FAILED
    async with sim_and_driver(sim_kw={"net_standby": 0.2, "wol_ignored": True}) as (sim, drv):
        hub = await start_hub(tmp_path, drv, profile={
            "key_interval_ms": 0, "landing": "leave",
            "wake": {"evidence_timeout_ms": 800, "ws_wait_ms": 200, "ui_ready_ms": 0, "poll_ms": 100}})
        s = Rec(hub=hub)
        await drv.send_key("KEY_POWER")
        await asyncio.sleep(0.5)                                  # deep standby
        assert sim.state.power == "standby"
        await send(hub, s, "cmd.tool", {"tool": "power", "args": {"state": "on"}})
        r = s.last("cmd.result")
        assert r["status"] == "failed" and r["detail"] == POWER_ON_FAILED, r
        assert r["data"]["hint"] == "power_on_with_mobile" and r["data"]["sent"] == ["wol"]
        assert sim.state.power == "standby" and "KEY_POWER" not in keys(sim)[1:]
        await hub.stop()


async def test_state_reflects_sim(tmp_path):
    async with sim_and_driver() as (sim, drv):
        await sim.set_volume(33) if hasattr(sim, "set_volume") else None
        hub = await start_hub(tmp_path, drv)
        await hub.poller.refresh()
        b = hub.state.update_body()
        assert b["power"]["value"] == "on" and b["volume"]["value"] == sim.state.volume
        await hub.stop()
