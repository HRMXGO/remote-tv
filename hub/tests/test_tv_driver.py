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


async def test_catalog_probe_is_serial_and_skips_alternate_ids(monkeypatch):
    """Real TU7000: app status is ~1.5 s and serialized; probing in parallel only times out."""
    async with sim_and_driver(sim_kw={"installed_app_list": False}) as (sim, drv):
        real = drv.rest.app_status
        calls: list[str] = []
        active = peak = 0

        async def slow(app_id):
            nonlocal active, peak
            calls.append(app_id)
            active += 1
            peak = max(peak, active)
            try:
                await asyncio.sleep(0.01)
                return await real(app_id)
            finally:
                active -= 1

        monkeypatch.setattr(drv.rest, "app_status", slow)
        apps = await drv.list_apps()
        assert peak == 1                                   # one request at a time
        assert "11101200001" not in calls                  # Netflix found on its first id
        assert {a.name for a in apps} >= {"YouTube", "Netflix"}
        assert len(calls) == len(set(calls))


async def test_catalog_probe_retries_then_gives_up_without_caching(monkeypatch):
    from remotetv.tv.http import TVUnreachable
    async with sim_and_driver(sim_kw={"installed_app_list": False}) as (sim, drv):
        real = drv.rest.app_status
        calls: list[str] = []
        dropped_once: set[str] = set()

        async def flaky(app_id):
            calls.append(app_id)
            if app_id == YT and app_id not in dropped_once:   # one dropped reply: retried
                dropped_once.add(app_id)
                raise TVUnreachable("TimeoutError: ")
            if len(set(calls)) > 3:                          # then the TV goes away
                raise TVUnreachable("TimeoutError: ")
            return await real(app_id)

        monkeypatch.setattr(drv.rest, "app_status", flaky)
        monkeypatch.setattr(asyncio, "sleep", _no_sleep(asyncio.sleep))
        apps = await drv.list_apps()
        assert calls[:2] == [YT, YT] and YT in {a.app_id for a in apps}
        assert drv._apps_cache is None                     # partial list is not cached
        n = len(calls)
        assert n <= 3 + 1 + drv.PROBE_GIVE_UP_AFTER * drv.PROBE_ATTEMPTS
        monkeypatch.setattr(drv.rest, "app_status", real)
        again = await drv.list_apps()                      # TV back: a full probe runs
        assert len(again) > len(apps) and drv._apps_cache is not None


async def test_slow_app_status_leaves_only_the_app_unknown(monkeypatch):
    async with sim_and_driver() as (sim, drv):
        assert (await drv.launch_app(YT)).status == Status.VERIFIED
        monkeypatch.setattr(drv, "STATE_APP_CHECK_S", 0.05)

        async def stuck(app_id):
            await asyncio.sleep(1)
        monkeypatch.setattr(drv, "app_status", stuck)
        st = await asyncio.wait_for(drv.get_state(), timeout=0.5)
        assert st.power == "on" and st.app is None


def _no_sleep(orig):
    async def fast(t, *a, **k):
        return await orig(0, *a, **k)
    return fast


async def test_launch_falls_back_to_websocket_when_rest_errors(monkeypatch):
    async with sim_and_driver() as (sim, drv):
        from remotetv.tv.http import TVHttpError

        async def boom(app_id):
            raise TVHttpError(500, "rest broken")
        monkeypatch.setattr(drv.rest, "launch", boom)
        r = await drv.launch_app(YT)
        assert r.channel == "samsung_ws" and r.status == Status.VERIFIED
        assert any(e["kind"] == "launch" and e["channel"] == "ws" for e in sim.log)


async def test_launch_with_a_deep_link():
    # launch_app content -> the WebSocket metaTag (REST can't carry launch data); opt-in, per app.
    async with sim_and_driver() as (sim, drv):
        n = len(sim.log)
        r = await drv.launch_app(YT, "search_query=lofi+beats")
        assert r.status == Status.VERIFIED and r.channel == "samsung_ws"
        assert r.tool.args == {"app_id": YT, "deep_link": True}        # the query itself isn't logged
        launches = [e for e in sim.log[n:] if e["kind"] == "launch"]
        assert [(e["channel"], e["action_type"], e["meta"]) for e in launches] == \
            [("ws", "DEEP_LINK", "search_query=lofi+beats")]
        # Without one: REST first, as before.
        n = len(sim.log)
        await drv.launch_app(YT)
        assert [e["channel"] for e in sim.log[n:] if e["kind"] == "launch"] == ["rest"]


async def test_rest_launch_gets_its_own_timeout(monkeypatch):
    # A 2020 TU7000 answers POST applications/<id> only after ~4.3 s. With rest_timeout_s (2 s) the
    # launch timed out, then went out again over the WebSocket.
    async with sim_and_driver() as (sim, drv):
        seen = []
        orig = drv.rest._req

        async def spy(method, path, timeout=None):
            seen.append((method, path, timeout))
            return await orig(method, path, timeout)
        monkeypatch.setattr(drv.rest, "_req", spy)
        r = await drv.launch_app(YT)
        assert drv.cfg.launch_timeout_s == 6.0 > drv.cfg.rest_timeout_s
        assert ("POST", f"applications/{YT}", drv.cfg.launch_timeout_s) in seen
        assert r.channel == "samsung_rest" and r.status == Status.VERIFIED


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
        # keyboard closed: nothing is sent, and the user is told why
        n = len(sim.log)
        r = await drv.send_text("x")
        assert r.status == Status.FAILED and r.data["reason"] == "keyboard_closed"
        assert r.data["delivered"] is False and "search box" in r.detail
        assert not [e for e in sim.log[n:] if e["kind"] in ("text", "text_received_broadcast")]


async def test_text_on_a_tv_that_commits_at_once():
    # Real TV (2020 TU7000, 2026-12-05): text lands only after a textReceived broadcast in the same
    # keyboard session (a session-wide broadcast from an earlier keyboard was not enough: the TV
    # left the search box), then the TV commits it and closes the field (imeDone, no imeEnd).
    async with sim_and_driver() as (sim, drv):
        sim.opts.text_needs_broadcast = sim.opts.commit_on_text = True
        await sim.set_ime(True)
        await asyncio.sleep(0.05)
        r = await drv.send_text("lofi", submit=True)
        assert r.status == Status.SENT_UNVERIFIED and r.data["committed"] is True
        assert r.detail == "typed; the TV closed its keyboard" and not drv.ime_open
        assert sim.state.submitted == ["lofi"]
        assert not [e for e in sim.log if e["kind"] == "text_end"]       # no SendInputEnd after a commit
        # A second TV keyboard: the broadcast goes again before its first text.
        await sim.set_ime(True)
        await asyncio.sleep(0.05)
        await drv.send_text("beats", submit=True)
        assert sim.state.submitted == ["lofi", "beats"]
        assert sum(e["kind"] == "text_received_broadcast" for e in sim.log) == 2


async def test_text_submit_with_enter_profile():
    async with sim_and_driver(cfg_kw={"text_submit": "enter"}) as (sim, drv):
        await sim.set_ime(True)
        await asyncio.sleep(0.05)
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


async def test_wol_targets_broadcast_subnet_and_unicast():
    from remotetv.tv.wol import wol_targets
    assert wol_targets("255.255.255.255", 9, "192.168.1.236") == [
        ("255.255.255.255", 9), ("255.255.255.255", 7), ("192.168.1.255", 9), ("192.168.1.255", 7),
        ("192.168.1.236", 9), ("192.168.1.236", 7)]
    assert wol_targets("192.168.1.255", 9, "192.168.1.236") == [   # configured subnet broadcast: no duplicate
        ("192.168.1.255", 9), ("192.168.1.255", 7), ("192.168.1.236", 9), ("192.168.1.236", 7)]
    assert wol_targets("127.0.0.1", 18009, "127.0.0.1") == [("127.0.0.1", 18009)]   # the sim: its own port only
    assert wol_targets("255.255.255.255", 9, "living-room-tv.local") == [("255.255.255.255", 9), ("255.255.255.255", 7)]


async def test_arp_parsing_macos_and_linux():
    from remotetv.tv.wol import parse_arp
    mac_os = "? (192.168.1.236) at 5c:c1:d7:2c:7d:45 on en0 ifscope [ethernet]\n"
    assert parse_arp(mac_os, "192.168.1.236") == "5c:c1:d7:2c:7d:45"
    assert parse_arp("? (192.168.1.23) at 0:11:2:a:b:c on en0 ifscope [ethernet]", "192.168.1.23") == "00:11:02:0a:0b:0c"
    assert parse_arp(mac_os, "192.168.1.23") is None                   # another host's line
    assert parse_arp("? (192.168.1.236) at (incomplete) on en0 ifscope [ethernet]", "192.168.1.236") is None
    assert parse_arp("192.168.1.236 (192.168.1.236) -- no entry", "192.168.1.236") is None
    linux = ("IP address       HW type     Flags       HW address            Mask     Device\n"
             "192.168.1.236    0x1         0x2         5c:c1:d7:2c:7d:45     *        eth0\n"
             "192.168.1.9      0x1         0x0         00:00:00:00:00:00     *        eth0\n")
    assert parse_arp(linux, "192.168.1.236") == "5c:c1:d7:2c:7d:45"
    assert parse_arp(linux, "192.168.1.9") is None


async def test_wol_also_targets_the_port_in_use_learned_from_arp(monkeypatch):
    """A set whose device-info wifiMac isn't the port in use: ARP adds the port's MAC (the TU7000's
    wifiMac is already its active wired port, so there both are the same and WoL sends it once)."""
    import remotetv.tv.driver as driver_mod

    async def fake_arp(ip):
        return "5c:c1:d7:2c:7d:45"
    monkeypatch.setattr(driver_mod, "arp_mac", fake_arp)
    async with sim_and_driver(cfg_kw={"mac_wired": "", "mac_wireless": ""}) as (sim, drv):
        await drv.device_info()
        r = await drv.wake_on_lan()
        assert r.data["macs"] == ["5c:c1:d7:2c:7d:45", "02:00:5E:10:00:01"]


async def test_send_wol_to_skips_a_failing_target():
    import socket
    from remotetv.tv.wol import magic_packet, send_wol_to
    rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    rx.bind(("127.0.0.1", 0))
    rx.settimeout(1.0)
    port = rx.getsockname()[1]
    try:
        n = await send_wol_to(["5c:c1:d7:2c:7d:45", "5C-C1-D7-2C-7D-45"], [("::1", 9), ("127.0.0.1", port)],
                              packets=2, interval_ms=10)
        assert n == 2                                     # the same MAC once per round; ::1 skipped
        assert rx.recv(200) == magic_packet("5c:c1:d7:2c:7d:45")
    finally:
        rx.close()
    with pytest.raises(OSError):
        await send_wol_to(["5c:c1:d7:2c:7d:45"], [("::1", 9)], packets=1)


async def test_network_standby_key_power_wakes_it_even_with_wol_ignored():
    """2020 TU7000: after off, REST answers PowerState "standby" and the WebSocket takes new
    clients for a while (sim net_standby); KEY_POWER then turns it on. WoL is ignored."""
    async with sim_and_driver(sim_kw={"net_standby": 3.0, "wol_ignored": True},
                              cfg_kw={"evidence_strong": ["rest_power_field"]}) as (sim, drv):
        st = await drv.get_state()
        assert st.power == "on" and drv.rest_power_state == "on"
        r = await drv.power_key_if_standby()                     # on: never the toggle
        assert r.status == Status.UNSUPPORTED and sim.state.power == "on"
        await drv.send_key("KEY_POWER")
        await asyncio.sleep(0.2)
        st = await drv.get_state()
        assert st.power == "standby" and st.evidence["power"] == "strong" and drv.rest_power_state == "standby"
        r = await drv.wake_on_lan()
        assert r.status == Status.SENT_UNVERIFIED                # left, but this TV ignores it
        r = await drv.power_key_if_standby()
        assert r.status == Status.SENT_UNVERIFIED and r.channel == "samsung_ws", r
        st = await drv.wait_until_on(3.0, poll_s=0.05)
        assert st.power == "on" and sim.state.power == "on"
        assert any(e["kind"] == "magic_packet" and e.get("ignored") for e in sim.log)


async def test_deep_standby_gets_no_key_power():
    async with sim_and_driver(sim_kw={"net_standby": 0.3}) as (sim, drv):
        await drv.send_key("KEY_POWER")
        await asyncio.sleep(0.6)                                 # past network standby: all down
        st = await drv.get_state()
        assert st.power == "standby" and drv.rest_power_state is None
        n = len(sim.log)
        r = await drv.power_key_if_standby()
        assert r.status == Status.UNSUPPORTED and r.data["delivered"] is False
        assert not any(e.get("key") == "KEY_POWER" for e in sim.log[n:])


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
