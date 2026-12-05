"""Executor contract suite, black-box over the wire (plan v4 8.4: "one contract
test suite defines conformance for any executor, local or remote").

A port of hub/tests/test_exec_server.py that needs no access to the executor's
internals. Where the Python tests read the mock backend's log, this suite uses
the optional `sys.trace` op (gadget dev builds, hostsim); where they poke the
mock TV, it uses the optional `sim.*` ops (hostsim). Missing optional ops skip
those checks, so the same file runs against:
  - the Python mock executor (the oracle):  unix:/tmp/...sock
  - the host build of the firmware:         tls://127.0.0.1:<port>  (hostsim)
  - the gadget on Wi-Fi:                     tls://<ip>:7878
Run through conformance/run_conformance.py.
"""
import asyncio
import sys
from pathlib import Path

import pytest

from rtvexec import Conn, PinMismatch, Target

HUB = Path(__file__).resolve().parents[3] / "hub"
sys.path.insert(0, str(HUB))
from remotetv_exec.ir import samsung32  # noqa: E402  (the oracle's IR generator)

pytestmark = pytest.mark.asyncio
CAPS = ("kbd", "mouse", "consumer", "cec", "ir_tx", "ir_rx", "wol", "hdmi_out", "usb_rebind")
NOT_DELIVERED = {"E_PROTO", "E_BAD_ARG", "E_EXPIRED", "E_SEQ", "E_BUSY", "E_RATE", "E_UNSUPPORTED",
                 "E_USB_DOWN", "E_CEC_UNCONFIGURED", "E_PRIV"}


async def trace(conn, iface=None, clear=False):
    r = (await conn.call("sys.trace", {"clear": clear}))["r"]
    return [h["report"] for h in r["hid"] if iface is None or h["iface"] == iface], r["ir"]


# ------------------------------------------------------------------ handshake

async def test_hello_and_caps(conn):
    h = conn.hello
    assert h["proto"] == 1
    assert set(CAPS) <= set(h["caps"]) and all(isinstance(h["caps"][c], bool) for c in CAPS)
    assert h["caps"]["kbd"] is True
    assert h["limits"]["max_seq"] == 64 and h["limits"]["max_key_hz"] > 0 and h["limits"]["max_hold_ms"] > 0
    assert isinstance(h["clock_us"], int) and h["backend"]


async def test_protocol_violations(target):
    raw = await Conn(target).open_raw()
    try:
        await raw.send({"k": "req", "id": "a", "seq": 1, "op": "status.get", "a": {}})
        assert (await raw.recv())["err"] == "E_PROTO"          # hello must be first
        await raw.send({"k": "req", "id": "b", "seq": 2, "op": "hello", "a": raw.hello_args(proto=[9])})
        assert (await raw.recv())["err"] == "E_PROTO"          # no common version
        await raw.send({"k": "req", "id": "c", "seq": 3, "op": "hello", "a": raw.hello_args()})
        f = await raw.recv()
        assert f["ok"] is True and f["id"] == "c"
        await raw.send({"k": "req", "id": "d", "seq": 3, "op": "heartbeat", "a": {}})
        f = await raw.recv()
        assert f["err"] == "E_SEQ" and f["id"] == "d"
        await raw.send({"k": "req", "id": "e", "seq": 4, "op": "nope", "a": {}})
        assert (await raw.recv())["err"] == "E_UNSUPPORTED"
        await raw.send({"k": "req", "id": "f", "seq": 5, "op": "hid.key", "a": {"usage": 999}})
        f = await raw.recv()
        assert f["err"] == "E_BAD_ARG" and "rx_us" in f and "done_us" in f
        await raw.send({"k": "req", "id": 7, "seq": 6, "op": "heartbeat", "ttl_ms": 0})
        f = await raw.recv()
        assert f["err"] == "E_BAD_ARG" and f["id"] == 7
        await raw.send({"k": "req", "id": "g", "seq": 7, "op": "heartbeat", "a": 5})
        assert (await raw.recv())["err"] == "E_BAD_ARG"
        await raw.send({"k": "res", "id": "h", "seq": 8, "op": "heartbeat"})
        assert (await raw.recv())["err"] == "E_PROTO"
        await raw.send({"k": "req", "id": "i", "seq": 9, "op": "heartbeat"})
        assert (await raw.recv())["ok"] is True
    finally:
        raw.w.close()


@pytest.mark.parametrize("payload", [b"\x00\x00\x00\x00", b"\x00\x00\x40\x01", b"\x00\x00\x00\x03abc"])
async def test_bad_frames_close_the_connection(target, payload):
    raw = await Conn(target).open_raw()
    try:
        raw.w.write(payload)
        await raw.w.drain()
        f = await raw.recv()
        assert f["err"] == "E_PROTO" and f["id"] is None
        assert await raw.recv() is None                       # then EOF
    finally:
        raw.w.close()


# ------------------------------------------------------------------ HID

async def test_hid_tap(conn, feat):
    res = await conn.call("hid.key", {"iface": "kbd", "usage": 0x52, "action": "tap"})
    assert res["ok"] and res["done_us"] >= res["rx_us"]
    if feat["trace"]:
        kbd, _ = await trace(conn, "kbd")
        assert kbd == ["0000520000000000", "0000000000000000"]
    res = await conn.call("hid.key", {"iface": "consumer", "usage": 0xE9})
    assert res["ok"]
    if feat["trace"]:
        cons, _ = await trace(conn, "consumer")
        assert cons == ["e900", "0000"]


async def test_usb_down_and_timeout(conn, feat):
    if not feat["sim"]:
        pytest.skip("needs sim.set (hostsim) to unplug the TV")
    await conn.call("sim.set", {"usb": "suspended"})
    res = await conn.call("hid.key", {"iface": "consumer", "usage": 0xE9})
    assert res["err"] == "E_USB_DOWN" and res["err"] in NOT_DELIVERED
    await conn.call("sim.set", {"usb": "configured", "hid_timeout": True})
    res = await conn.call("hid.key", {"usage": 0x28})
    assert res["err"] == "E_USB_TIMEOUT" and res["err"] not in NOT_DELIVERED   # ambiguous
    await conn.call("sim.set", {"hid_timeout": False})


async def test_ttl_expiry_and_busy(conn):
    slow = asyncio.create_task(conn.call("hid.seq", {"keys": [[0, 4], [0, 5], [0, 6]], "interval_ms": 150}))
    await asyncio.sleep(0.02)
    expired = await conn.call("hid.key", {"usage": 0x52}, ttl_ms=50)
    assert expired["err"] == "E_EXPIRED"
    assert (await slow)["r"]["sent"] == 3
    slow = asyncio.create_task(conn.call("hid.seq", {"keys": [[0, 4], [0, 5]], "interval_ms": 300}))
    await asyncio.sleep(0.02)
    results = await asyncio.gather(*[conn.call("hid.key", {"usage": 0x04}, ttl_ms=8000) for _ in range(40)])
    errs = [r.get("err") for r in results]
    assert errs.count("E_BUSY") >= 7
    assert all(r["ok"] for r in results if r.get("err") != "E_BUSY")
    await slow


async def test_long_press_cap_and_release(conn, feat, target):
    hold_cap = feat["limits"]["max_hold_ms"]
    r = await conn.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": hold_cap + 1000})
    assert r["err"] == "E_RATE"
    assert (await conn.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 100}))["ok"]
    if feat["trace"]:
        assert (await trace(conn, "kbd"))[0][-1] == "00003e0000000000"
    await asyncio.sleep(0.25)
    if feat["trace"]:
        assert (await trace(conn, "kbd"))[0][-1] == "0000000000000000"
    # A key held at disconnect is released.
    other = await Conn(target).open()
    assert (await other.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 1500}))["ok"]
    await other.close()
    await asyncio.sleep(0.1)
    if feat["trace"]:
        assert (await trace(conn, "kbd"))[0][-1] == "0000000000000000"
    if feat["sys"]:
        assert (await conn.call("sys.health"))["r"]["held_keys"] == 0
    # up releases immediately
    await conn.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 1500})
    assert (await conn.call("hid.key", {"usage": 0x3E, "action": "up"}))["ok"]
    if feat["trace"]:
        assert (await trace(conn, "kbd"))[0][-1] == "0000000000000000"


async def test_flush(conn):
    slow = asyncio.create_task(conn.call("hid.seq", {"keys": [[0, 4], [0, 5]], "interval_ms": 200}))
    await asyncio.sleep(0.02)
    queued = [asyncio.create_task(conn.call("hid.key", {"usage": 4}, ttl_ms=5000)) for _ in range(3)]
    await asyncio.sleep(0.02)
    fl = await conn.call("flush", {})
    assert fl["ok"] and fl["r"]["dropped"] == 3
    assert all(r["err"] == "E_EXPIRED" for r in await asyncio.gather(*queued))
    await slow


async def test_mouse_click(conn, feat):
    if not feat["caps"]["mouse"]:
        assert (await conn.call("hid.mouse", {"dx": 1}))["err"] == "E_UNSUPPORTED"
        return
    assert (await conn.call("hid.mouse", {"dx": 200, "dy": 0, "buttons": 1}))["ok"]
    if feat["trace"]:
        assert (await trace(conn, "mouse"))[0] == ["017f0000", "01490000", "00000000"]


async def test_hid_seq_partial_failure(conn, feat):
    if not feat["sim"]:
        pytest.skip("needs sim.set to fail the USB link mid-sequence")
    await conn.call("sim.set", {"hid_fail_after": 4})
    r = await conn.call("hid.seq", {"keys": [[0, 4], [0, 5], [0, 6], [0, 7], [0, 8]]})
    assert r["err"] == "E_USB_DOWN" and r["r"]["sent"] == 2
    await conn.call("sim.set", {"hid_fail_after": -1})


async def test_hid_arg_validation(conn):
    assert (await conn.call("hid.seq", {"keys": []}))["err"] == "E_BAD_ARG"
    assert (await conn.call("hid.seq", {"keys": [[0, 4]] * 65}))["err"] == "E_BAD_ARG"
    assert (await conn.call("hid.key", {"iface": "mouse", "usage": 4}))["err"] == "E_BAD_ARG"
    assert (await conn.call("hid.key", {"usage": 4, "action": "wiggle"}))["err"] == "E_BAD_ARG"
    assert (await conn.call("hid.key", {"usage": 4, "action": "down"}))["err"] == "E_BAD_ARG"   # no hold_ms
    assert (await conn.call("hid.key", {"usage": "0x52"}))["ok"]          # Python int(x, 0) semantics


# ------------------------------------------------------------------ CEC

async def test_cec(conn, feat):
    if not feat["caps"]["cec"]:
        assert (await conn.call("cec.tx", {"to": 0, "opcode": 4}))["err"] == "E_UNSUPPORTED"
        assert (await conn.call("cec.claim", {}))["err"] == "E_UNSUPPORTED"
        return
    await conn.call("cec.release", {})
    assert (await conn.call("cec.tx", {"to": 0, "opcode": 0x8F}))["err"] == "E_CEC_UNCONFIGURED"
    assert (await conn.call("cec.tx", {"to": 15, "opcode": 0x36}))["err"] == "E_BAD_ARG"
    r = await conn.call("cec.claim", {"type": "playback", "osd_name": "Remote TV"})
    assert r["ok"]
    assert (await conn.call("cec.tx", {"to": 15, "opcode": 0x82, "params": [0x10, 0x00]}))["err"] == "E_BAD_ARG"
    r = await conn.call("cec.tx", {"to": 5, "opcode": 0x8F})
    assert r["err"] == "E_CEC_NACK" and r["err"] not in NOT_DELIVERED
    await conn.call("cec.release", {})


# ------------------------------------------------------------------ IR

async def test_ir(conn, feat):
    if not feat["caps"]["ir_tx"]:
        assert (await conn.call("ir.tx", {"proto": "samsung32", "code": "0xE0E09966"}))["err"] == "E_UNSUPPORTED"
        return
    r = await conn.call("ir.tx", {"proto": "samsung32", "code": "0xE0E09966", "repeat": 0})
    assert r["ok"]
    if feat["trace"]:
        _, ir = await trace(conn)
        assert ir[-1]["us"] == samsung32(0xE0E09966, 0) and ir[-1]["carrier_hz"] == 38000
    assert (await conn.call("ir.tx", {"proto": "raw", "us": [100, 200]}))["err"] == "E_BAD_ARG"
    assert (await conn.call("ir.tx", {"proto": "raw", "carrier_hz": 36000, "us": [900, 450, 900]}))["ok"]
    assert (await conn.call("ir.tx", {"code": "0xE0E0E01F", "repeat": 2}))["ok"]
    if feat["trace"]:
        _, ir = await trace(conn)
        assert ir[-1]["us"] == samsung32(0xE0E0E01F, 2)
    assert (await conn.call("ir.tx", {"code": "nothex"}))["err"] == "E_BAD_ARG"
    if feat["sim"]:
        await conn.call("sim.set", {"ir_fail": True})
        r = await conn.call("ir.tx", {"code": "0xE0E0F00F"})
        assert r["err"] == "E_IR" and r["err"] not in NOT_DELIVERED
        await conn.call("sim.set", {"ir_fail": False})
    learned = await conn.call("ir.learn", {"action": "start", "timeout_ms": 200})
    if feat["caps"]["ir_rx"]:
        assert learned["ok"] and len(learned["r"]["raw"]) % 2 == 1
    else:
        assert learned["err"] == "E_UNSUPPORTED"


# ------------------------------------------------------------------ events

async def test_events_and_overflow(conn, feat):
    if not feat["sim"]:
        pytest.skip("needs sim.emit / sim.set to produce events")
    sub = (await conn.call("cec.subscribe"))["r"]["sub"]
    ssub = (await conn.call("status.subscribe"))["r"]["sub"]
    await conn.call("sim.set", {"usb": "suspended"})
    evs = await conn.wait_events(1)
    assert evs[0]["ev"] == "usb.state" and evs[0]["sub"] == ssub and evs[0]["d"]["state"] == "suspended"
    await conn.call("sim.set", {"usb": "configured"})
    await conn.wait_events(2)
    conn.events.clear()
    await conn.call("sim.emit", {"kind": "cec", "ev": "cec.rx", "d": {"from": 0, "to": 15, "opcode": 0x36,
                                                                       "params": []}, "count": 300})
    got = await conn.wait_events(257)
    got = [e for e in got if e["sub"] == sub]
    assert got[0]["ev"] == "overflow" and got[0]["d"]["dropped"] == 44
    assert len(got) == 257 and got[-1]["d"]["i"] == 299
    ns = [e["n"] for e in got]
    assert ns == list(range(ns[0], ns[0] + 257))


# ------------------------------------------------------------------ ctl / status

async def test_ctl_ops_and_status(conn, feat):
    assert (await conn.call("wol.tx", {"mac": "nope"}))["err"] == "E_BAD_ARG"
    # A valid wol.tx is only sent where WoL is fake (sim) or absent; the gadget would really broadcast it.
    if feat["sim"] or not feat["caps"]["wol"]:
        r = await conn.call("wol.tx", {"mac": "aa:bb:cc:dd:ee:ff", "count": 1})
        assert r["ok"] if feat["caps"]["wol"] else r["err"] == "E_UNSUPPORTED"
    r = await conn.call("hdmi.set", {"mode": "weird"})
    assert r["err"] == ("E_BAD_ARG" if feat["caps"]["hdmi_out"] else "E_UNSUPPORTED")
    if not feat["caps"]["usb_rebind"]:
        assert (await conn.call("usb.rebind", {"variant": "none"}))["err"] == "E_UNSUPPORTED"
    st = await conn.call("status.get", {})
    assert st["r"]["usb"]["state"] == "configured" and "queues" in st["r"]


async def test_gadget_sys_ops(conn, feat):
    if not feat["sys"]:
        pytest.skip("sys.caps/sys.health are gadget ops (addendum 01)")
    c = (await conn.call("sys.caps"))["r"]
    assert c["proto"] == [1] and c["caps"] == conn.hello["caps"] and c["fw"]
    h = (await conn.call("sys.health"))["r"]
    assert h["uptime_s"] >= 0 and h["usb"] and h["conns"] >= 1 and "queues" in h


# ------------------------------------------------------------------ remote profile (5.10)

async def test_silence_releases_keys(conn, target, feat):
    if not feat["remote"] or not feat["sys"]:
        pytest.skip("5.10 remote-profile rule; needs sys.health")
    watcher = conn
    quiet = await Conn(target).open(heartbeat=False)
    try:
        assert (await quiet.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 3000}))["ok"]
        assert (await watcher.call("sys.health"))["r"]["held_keys"] == 1
        await asyncio.sleep(0.75)          # > 500 ms without frames from the presser
        assert (await watcher.call("sys.health"))["r"]["held_keys"] == 0
    finally:
        await quiet.close()


async def test_auth_required(target, feat):
    if not feat["auth"]:
        pytest.skip("executor does not authenticate clients")
    raw = await Conn(target).open_raw()
    try:
        a = raw.hello_args()
        a.pop("auth", None)
        await raw.send(raw.req("hello", a))
        f = await raw.recv()
        assert f["err"] == "E_PROTO" and f["msg"].startswith("auth")
        assert await raw.recv() is None
    finally:
        raw.w.close()
    await asyncio.sleep(0.2)
    raw = await Conn(target).open_raw()
    try:
        a = raw.hello_args()
        a["auth"] = "00" * 32
        await raw.send(raw.req("hello", a))
        assert (await raw.recv())["err"] == "E_PROTO"
        assert await raw.recv() is None
    finally:
        raw.w.close()


async def test_pin_mismatch(target):
    if target.kind != "tls" or not target.pin:
        pytest.skip("TLS target with a pin only")
    bad = Target(target.url, "00" * 32, target.kid, target.key)
    with pytest.raises(PinMismatch):
        await Conn(bad).open_raw()
