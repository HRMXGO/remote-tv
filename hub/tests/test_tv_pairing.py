"""Pairing, token store, certificate pinning, reconnect (plan 6.2, 8.1, 9.5)."""
from __future__ import annotations

import asyncio
import json
import os
import stat

import pytest

from _tv_sim import sim_and_driver  # also fixes sys.path
from remotetv.interfaces import Status
from remotetv.tv import ConnState, PairingError, SamsungConfig, SamsungTVDriver, TokenStore
from remotetv.tv.wol import magic_packet

pytestmark = pytest.mark.asyncio


def prompts(sim):
    return [e for e in sim.log if e["kind"] == "allow_prompt"]


async def test_pair_stores_token_and_cert_then_reconnects_without_prompt(tmp_path):
    path = str(tmp_path / "tok" / "tv_tokens.json")
    async with sim_and_driver(token_path=path) as (sim, drv):
        assert drv.conn_state == "connected"
        rec = TokenStore(path).get("tv_01")
        assert rec["token"] and rec["cert_sha256"] == sim.cert_der_sha256
        assert rec["client_name"] == "RemoteTV Hub"
        assert stat.S_IMODE(os.stat(path).st_mode) == 0o600
        assert len(prompts(sim)) == 1
        # a fresh driver process with the same store reconnects silently
        drv2 = SamsungTVDriver(drv.cfg, TokenStore(path))
        try:
            await drv2.connect()
            assert drv2.conn_state == "connected"
            assert len(prompts(sim)) == 1
        finally:
            await drv2.close()


async def test_manual_allow_reports_awaiting_allow(tmp_path):
    async with sim_and_driver(sim_kw={"pairing": "manual"}, pair=False) as (sim, drv):
        states = []
        drv.add_listener(lambda ev, d: states.append(d["state"]) if ev == "conn_state" else None)
        task = asyncio.create_task(drv.pair())
        for _ in range(50):
            await asyncio.sleep(0.05)
            if "awaiting_allow" in states:
                break
        assert "awaiting_allow" in states
        assert sim.snapshot()["pending_prompts"] == 1
        sim._resolve_prompts(True)
        assert await task == "connected"
        assert drv.paired


async def test_deny_and_prompt_timeout(tmp_path):
    async with sim_and_driver(sim_kw={"pairing": "deny"}, pair=False) as (sim, drv):
        assert await drv.pair() == "denied"
        assert not drv.paired
    async with sim_and_driver(sim_kw={"pairing": "timeout"},
                              cfg_kw={"allow_timeout_s": 1.0, "prompt_detect_s": 0.2},
                              pair=False) as (sim, drv):
        with pytest.raises(PairingError) as ei:
            await drv.connect()
        assert ei.value.state == ConnState.DENIED


async def test_revoked_token_is_unauthorized_and_cleared(tmp_path):
    async with sim_and_driver() as (sim, drv):
        await drv.close()
        await sim._c_tokens_clear(None)  # noqa: SLF001
        sim.opts.pairing = "deny"
        drv2 = SamsungTVDriver(drv.cfg, drv.tokens)
        try:
            with pytest.raises(PairingError) as ei:
                await drv2.connect()
            assert ei.value.state == ConnState.UNAUTHORIZED
            assert not drv2.paired  # token dropped so the next pair() starts clean
        finally:
            await drv2.close()


async def test_commands_never_raise_a_surprise_prompt():
    async with sim_and_driver(pair=False) as (sim, drv):
        r = await drv.send_key("KEY_VOLUP")
        assert r.status == Status.FAILED and r.data["delivered"] is False
        r = await drv.send_text("x")
        assert r.status == Status.FAILED
        assert prompts(sim) == []


async def test_cert_pin_warn_and_enforce(tmp_path):
    async with sim_and_driver() as (sim, drv):
        await drv.close()
        drv.tokens.update("tv_01", cert_sha256="00" * 32)
        events = []
        warn = SamsungTVDriver(drv.cfg, drv.tokens)
        warn.add_listener(lambda ev, d: events.append(ev))
        try:
            await warn.connect()
            assert warn.conn_state == "connected"
            assert warn.remote.cert_changed and "cert_changed" in events
            assert drv.tokens.get("tv_01")["cert_sha256"] == "00" * 32  # old pin kept
            await warn.close()
            warn.remote.accept_new_cert()
            warn2 = SamsungTVDriver(drv.cfg, drv.tokens)
            await warn2.connect()
            assert drv.tokens.get("tv_01")["cert_sha256"] == sim.cert_der_sha256
            await warn2.close()
        finally:
            await warn.close()
        drv.tokens.update("tv_01", cert_sha256="11" * 32)
        cfg = SamsungConfig(**{**drv.cfg.__dict__, "pin_policy": "enforce"})
        enf = SamsungTVDriver(cfg, drv.tokens)
        try:
            with pytest.raises(PairingError) as ei:
                await enf.connect()
            assert ei.value.state == ConnState.CERT_MISMATCH
        finally:
            await enf.close()


async def test_reconnects_after_drop():
    async with sim_and_driver() as (sim, drv):
        await drv.remote.drop_for_test()
        for _ in range(40):
            await asyncio.sleep(0.05)
            if drv.conn_state == "connected":
                break
        assert drv.conn_state == "connected"
        r = await drv.send_key("KEY_DOWN")
        assert r.status == Status.SENT_UNVERIFIED


async def test_reconnect_after_tv_sleeps_and_wakes():
    async with sim_and_driver() as (sim, drv):
        await sim.set_power("standby")
        await asyncio.sleep(0.6)  # backoff exhausted -> unreachable, slow REST poll
        assert drv.conn_state == "unreachable"
        await sim.set_power("on")
        for _ in range(40):
            await asyncio.sleep(0.05)
            if drv.conn_state == "connected":
                break
        assert drv.conn_state == "connected"


def _silent(sim):
    return sum(1 for e in sim.log if e["kind"] == "silent")


async def _wait_state(drv, want, timeout=6.0):
    for _ in range(int(timeout / 0.05)):
        if drv.conn_state == want:
            return
        await asyncio.sleep(0.05)


async def test_reconnect_keeps_trying_while_the_tv_boots():
    # Real TV (2020 TU7000, 2026-12-05): after a cold boot the remote socket opens but the TV says
    # nothing for ~30 s. That looked like an Allow prompt timing out, and the reconnect loop stopped
    # at "denied" for good. With a stored token it keeps trying.
    async with sim_and_driver(cfg_kw={"allow_timeout_s": 0.3, "prompt_detect_s": 0.1}) as (sim, drv):
        sim.opts.silent_connects = 2
        await drv.remote.drop_for_test()
        await _wait_state(drv, "connected")
        assert drv.conn_state == "connected" and _silent(sim) == 2
        r = await drv.send_key("KEY_DOWN")
        assert r.status == Status.SENT_UNVERIFIED


async def test_reconnect_gives_up_after_repeated_silence():
    from remotetv.tv.remote import SILENT_CONNECT_LIMIT
    async with sim_and_driver(cfg_kw={"allow_timeout_s": 0.2, "prompt_detect_s": 0.05}) as (sim, drv):
        sim.opts.silent_connects = 100        # a real Allow prompt nobody answers looks the same
        await drv.remote.drop_for_test()
        for _ in range(200):
            await asyncio.sleep(0.05)
            if _silent(sim) >= SILENT_CONNECT_LIMIT and drv.conn_state == "denied":
                break
        await asyncio.sleep(1.0)
        assert drv.conn_state == "denied" and _silent(sim) == SILENT_CONNECT_LIMIT


async def test_legacy_plain_ws_no_token():
    async with sim_and_driver(cfg_kw={"use_tls": False}, pair=False) as (sim, drv):
        drv.cfg.ws_port = drv.cfg.rest_port   # legacy remote lives on :8001
        await drv.connect()
        r = await drv.send_key("KEY_HOME")
        assert r.status == Status.SENT_UNVERIFIED
        assert drv.tokens.token("tv_01") is None


async def test_magic_packet_and_config():
    p = magic_packet("02:00:5E:10:00:01")
    assert p[:6] == b"\xff" * 6 and len(p) == 102
    with pytest.raises(ValueError):
        magic_packet("zz")
    cfg = SamsungConfig.from_dict({"host": "10.0.0.5", "mac_wired": "aa:bb:cc:dd:ee:ff",
                                   "reconnect_backoff_s": [1, 2]})
    assert cfg.macs == ["aa:bb:cc:dd:ee:ff"] and cfg.reconnect_backoff_s == (1.0, 2.0)
    with pytest.raises(ValueError):
        SamsungConfig.from_dict({"hots": "typo"})


async def test_token_store_file_format(tmp_path):
    path = tmp_path / "t.json"
    s = TokenStore(str(path))
    s.update("tv_01", token="123", cert_sha256="ab")
    data = json.loads(path.read_text())
    assert data["schema"] == 1 and data["tvs"]["tv_01"]["token"] == "123"
    s.update("tv_01", token=None)
    assert TokenStore(str(path)).token("tv_01") is None
