"""TVDriver behaviour against the simulator: keys, apps, text, volume, power evidence, WoL."""
from __future__ import annotations

import asyncio
import inspect

import pytest

from _tv_sim import sim_and_driver  # also fixes sys.path
from remotetv.interfaces import AppInfo, Status, TVDriver
from remotetv.tv import SamsungTVDriver, make_driver

pytestmark = pytest.mark.asyncio

YT = "111299001912"


def keys(sim):
    return [e for e in sim.log if e["kind"] == "key"]


async def test_conforms_to_protocol():
    drv: TVDriver = make_driver({"host": "127.0.0.1", "driver": "auto", "text_method": None})
    assert isinstance(drv, SamsungTVDriver) and drv.connection_state == "idle"
    for name in ("connect", "close", "send_key", "launch_app", "list_apps", "send_text",
                 "get_volume", "set_volume", "get_state", "wake_on_lan"):
        assert inspect.iscoroutinefunction(getattr(drv, name))
    await drv.close()


async def test_keys_are_sent_once_and_paced():
    async with sim_and_driver(cfg_kw={"key_interval_ms": 60}) as (sim, drv):
        r = await drv.send_keys(["KEY_UP", "KEY_DOWN", "KEY_LEFT"])
        assert r.status == Status.SENT_UNVERIFIED and r.data["sent"] == 3
        await asyncio.sleep(0.05)
        ks = keys(sim)
        assert [k["key"] for k in ks] == ["KEY_UP", "KEY_DOWN", "KEY_LEFT"]
        gaps = [b["t"] - a["t"] for a, b in zip(ks, ks[1:])]
        assert all(g >= 0.05 for g in gaps), gaps
        r = await drv.send_key("KEY_HOME", press="Press")
        await asyncio.sleep(0.05)
        assert r.status == Status.SENT_UNVERIFIED and keys(sim)[-1]["cmd"] == "Press"
        r = await drv.send_key("KEY_HOME", press="Bogus")
        assert r.status == Status.FAILED


async def test_ignored_key_is_still_only_sent_unverified():
    async with sim_and_driver(sim_kw={"ignore_keys": ("KEY_HDMI1",)}) as (sim, drv):
        r = await drv.send_key("KEY_HDMI1")
        assert r.status == Status.SENT_UNVERIFIED
        await asyncio.sleep(0.05)
        assert keys(sim)[-1]["ignored"] is True and sim.state.source == "TV"
        await drv.send_key("KEY_HDMI2")
        await asyncio.sleep(0.05)
        assert sim.state.source == "HDMI2"


async def test_volume_set_readback_and_steps():
    async with sim_and_driver() as (sim, drv):
        r = await drv.set_volume(35)
        assert r.status == Status.VERIFIED and r.channel == "upnp" and sim.state.volume == 35
        assert await drv.get_volume() == 35
        r = await drv.set_volume(250)
        assert r.tool.args["level"] == 100 and sim.state.volume == 100
        await drv.set_volume(20)
        r = await drv.adjust_volume(+3)
        assert r.status == Status.VERIFIED and r.data["volume"] == 23
        r = await drv.adjust_volume(-2)
        assert sim.state.volume == 21


async def test_volume_without_upnp_and_with_soundbar():
    async with sim_and_driver(sim_kw={"upnp": False}) as (sim, drv):
        assert await drv.get_volume() is None
        r = await drv.set_volume(30)
        assert r.status == Status.FAILED and r.data["delivered"] is False
        r = await drv.adjust_volume(2)
        assert r.status == Status.SENT_UNVERIFIED and sim.state.volume == 14
        # mute falls back to the toggle key, reported as "toggled"
        r = await drv.set_mute(True)
        assert r.status == Status.SENT_UNVERIFIED and r.detail == "toggled"
        await asyncio.sleep(0.05)
        assert sim.state.muted is True
    async with sim_and_driver(cfg_kw={"audio_output": "audio_system"}) as (sim, drv):
        r = await drv.set_volume(30)
        assert r.status == Status.UNSUPPORTED
        assert await drv.get_volume() is None


async def test_mute_setter_verified():
    async with sim_and_driver() as (sim, drv):
        r = await drv.set_mute(True)
        assert r.status == Status.VERIFIED and sim.state.muted
        r = await drv.set_mute(True)   # absolute: repeating is harmless
        assert sim.state.muted
        r = await drv.set_mute(False)
        assert r.status == Status.VERIFIED and not sim.state.muted
        r = await drv.set_mute(None)
        assert r.detail == "toggled"


async def test_launch_and_app_list():
    async with sim_and_driver() as (sim, drv):
        apps = await drv.list_apps()
        assert AppInfo(YT, "YouTube") in apps and len(apps) == 10
        r = await drv.launch_app(YT)
        assert r.status == Status.VERIFIED and r.channel == "samsung_rest"
        assert sim.state.foreground == YT
        st = await drv.get_state()
        assert st.app == YT and st.evidence["app"] == "strong"
        r = await drv.launch_app("does.not.exist")
        assert r.status == Status.FAILED and r.data.get("not_installed")
        r = await drv.close_app(YT)
        assert sim.state.foreground is None


async def test_app_list_falls_back_to_catalog_probe():
    async with sim_and_driver(sim_kw={"installed_app_list": False}) as (sim, drv):
        apps = await drv.list_apps()
        ids = {a.app_id for a in apps}
        assert YT in ids and "3201907018807" in ids and "org.tizen.browser" in ids
        assert "3202301029760" not in ids   # Max is not installed on the sim
        assert len({a.name for a in apps}) == len(apps)


async def test_launch_falls_back_to_websocket_when_rest_errors(monkeypatch):
    async with sim_and_driver() as (sim, drv):
        from remotetv.tv.http import TVHttpError

        async def boom(app_id):
            raise TVHttpError(500, "rest broken")
        monkeypatch.setattr(drv.rest, "launch", boom)
        r = await drv.launch_app(YT)
        assert r.channel == "samsung_ws" and r.status == Status.VERIFIED
        assert any(e["kind"] == "launch" and e["channel"] == "ws" for e in sim.log)


async def test_text_entry_network_text():
    async with sim_and_driver() as (sim, drv):
        imes = []
        drv.add_listener(lambda ev, d: imes.append(ev) if ev.startswith("ms.remote.ime") else None)
        await sim.set_ime(True)
        await asyncio.sleep(0.05)
        assert drv.ime_open
        r = await drv.send_text("star")
        assert r.status == Status.SENT_UNVERIFIED and r.data["ime_open"] is True
        r = await drv.send_text("star wars", submit=True)
        await asyncio.sleep(0.05)
        assert sim.state.submitted == ["star wars"]
        assert not drv.ime_open and imes == ["ms.remote.imeStart", "ms.remote.imeEnd"]
        assert sum(e["kind"] == "text_received_broadcast" for e in sim.log) == 1
        assert r.tool.args["text"] == "<redacted>"   # never log typed text
        # keyboard closed: still sent, but flagged
        r = await drv.send_text("x")
        assert r.data["ime_open"] is False


async def test_text_submit_with_enter_profile():
    async with sim_and_driver(cfg_kw={"text_submit": "enter"}) as (sim, drv):
        await sim.set_ime(True)
        await drv.send_text("abc", submit=True)
        await asyncio.sleep(0.05)
        assert sim.state.submitted == ["abc"] and keys(sim)[-1]["key"] == "KEY_ENTER"


async def test_pointer_moves():
    async with sim_and_driver() as (sim, drv):
        await drv.move_pointer(10, -4)
        await drv.move_pointer(5, 0)
        await asyncio.sleep(0.05)
        assert sim.state.pointer == [15, -4]


async def test_power_off_wol_and_evidence():
    async with sim_and_driver() as (sim, drv):
        st = await drv.get_state()
        assert st.power == "on" and st.evidence["power"] == "weak" and st.volume == 12
        await drv.send_key("KEY_POWER")
        await asyncio.sleep(0.1)
        st = await drv.get_state()
        assert st.power == "standby" and st.evidence["power"] == "weak"
        r = await drv.send_key("KEY_VOLUP")
        assert r.status == Status.FAILED and r.data["delivered"] is False
        r = await drv.wake_on_lan()
        assert r.status == Status.SENT_UNVERIFIED and r.channel == "wol"
        st = await drv.wait_until_on(3.0, poll_s=0.05)
        assert st.power == "on" and st.evidence["power"] == "strong"   # transition after wake
        assert any(e["kind"] == "magic_packet" and e["valid"] for e in sim.log)
        assert await drv.wait_ws(3.0)
        r = await drv.send_key("KEY_HOME")
        assert r.status == Status.SENT_UNVERIFIED


async def test_rest_linger_is_only_weak_evidence():
    async with sim_and_driver(sim_kw={"rest_linger": 1.0}) as (sim, drv):
        await sim.set_power("standby")
        st = await drv.get_state()
        # REST still answers (like a real set for ~60 s); the power field says standby
        assert st.power == "standby" and st.evidence["power"] == "weak"
    async with sim_and_driver(sim_kw={"rest_linger": 1.0},
                              cfg_kw={"evidence_strong": ["rest_power_field"]}) as (sim, drv):
        await sim.set_power("standby")
        st = await drv.get_state()
        assert st.power == "standby" and st.evidence["power"] == "strong"


async def test_wol_without_mac_is_unsupported_until_learned():
    async with sim_and_driver(cfg_kw={"mac_wired": "", "mac_wireless": ""}) as (sim, drv):
        await drv.device_info()     # learns wifiMac from REST device info
        r = await drv.wake_on_lan()
        assert r.status == Status.SENT_UNVERIFIED and r.data["macs"] == ["02:00:5E:10:00:01"]
    drv = make_driver({"host": "127.0.0.1"})
    r = await drv.wake_on_lan()
    assert r.status == Status.UNSUPPORTED
    await drv.close()


async def test_unreachable_tv_fails_fast():
    drv = make_driver({"host": "127.0.0.1", "rest_port": 1, "ws_port": 2, "upnp_port": 3,
                       "connect_timeout_s": 1.0})
    try:
        st = await drv.get_state()
        assert st.power == "standby" and st.evidence["power"] == "weak"
        r = await drv.launch_app(YT)
        assert r.status == Status.FAILED and r.data["delivered"] is False
        assert await drv.list_apps() == []
        assert (await drv.set_volume(5)).status == Status.FAILED
    finally:
        await drv.close()
