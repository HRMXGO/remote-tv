import asyncio
import json
import os
import shutil
import signal
import struct
import sys
import tempfile
from pathlib import Path

HUB = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HUB))

import pytest  # noqa: E402
import pytest_asyncio  # noqa: E402

from remotetv.execclient import ExecutorOps, NullExecutorClient, SocketExecutorClient  # noqa: E402
from remotetv.interfaces import Status  # noqa: E402
from remotetv_exec.backends.mock import MockBackend  # noqa: E402
from remotetv_exec.protocol import ExecError  # noqa: E402
from remotetv_exec.server import ExecutorServer, Limits  # noqa: E402


@pytest.fixture
def sock_path():
    d = tempfile.mkdtemp(prefix="rtvx")
    yield os.path.join(d, "e.sock")
    shutil.rmtree(d, ignore_errors=True)


@pytest_asyncio.fixture
async def rig(sock_path):
    backend = MockBackend(tv_power="on")
    srv = ExecutorServer(backend, limits=Limits(max_key_hz=1000, max_hold_ms=2000))
    await srv.start()
    await srv.serve_unix(sock_path)
    client = SocketExecutorClient(sock_path)
    yield srv, backend, client
    await client.close()
    await srv.close()


def hid_log(backend, iface=None):
    return [e["report"] for e in backend.log if e["ch"] == "hid" and (iface is None or e["iface"] == iface)]


class Raw:
    """Raw frame-level connection for protocol-violation tests."""

    async def open(self, path):
        self.r, self.w = await asyncio.open_unix_connection(path)
        return self

    async def send(self, obj):
        body = json.dumps(obj).encode()
        self.w.write(struct.pack(">I", len(body)) + body)
        await self.w.drain()

    async def recv(self):
        n = struct.unpack(">I", await self.r.readexactly(4))[0]
        return json.loads(await self.r.readexactly(n))

    def close(self):
        self.w.close()


@pytest.mark.asyncio
async def test_hello_and_caps(rig):
    srv, backend, client = rig
    caps = await client.capabilities()
    assert caps["kbd"] and caps["cec"] and caps["ir_tx"] and not caps["wol"]
    info = await client.hello_info()
    assert info["proto"] == 1 and info["limits"]["max_seq"] == 64 and info["backend"] == "mock"


@pytest.mark.asyncio
async def test_protocol_violations(rig, sock_path):
    raw = await Raw().open(sock_path)
    await raw.send({"k": "req", "id": "a", "seq": 1, "op": "status.get", "a": {}})
    f = await raw.recv()
    assert f["err"] == "E_PROTO"            # hello must be first
    await raw.send({"k": "req", "id": "b", "seq": 2, "op": "hello", "a": {"proto": [9]}})
    assert (await raw.recv())["err"] == "E_PROTO"   # no common version
    await raw.send({"k": "req", "id": "c", "seq": 3, "op": "hello", "a": {"proto": [1]}})
    assert (await raw.recv())["ok"] is True
    await raw.send({"k": "req", "id": "d", "seq": 3, "op": "heartbeat", "a": {}})
    f = await raw.recv()
    assert f["err"] == "E_SEQ" and f["id"] == "d"
    await raw.send({"k": "req", "id": "e", "seq": 4, "op": "nope", "a": {}})
    assert (await raw.recv())["err"] == "E_UNSUPPORTED"
    await raw.send({"k": "req", "id": "f", "seq": 5, "op": "hid.key", "a": {"usage": 999}})
    f = await raw.recv()
    assert f["err"] == "E_BAD_ARG" and "rx_us" in f and "done_us" in f
    raw.close()


@pytest.mark.asyncio
async def test_hid_tap_and_usb_down(rig):
    srv, backend, client = rig
    res = await client.call("hid.key", {"iface": "kbd", "usage": 0x52, "action": "tap"})
    assert res["ok"] and res["delivery"] == "done"
    assert hid_log(backend, "kbd") == ["0000520000000000", "0000000000000000"]
    backend.set_tv_power("standby")
    res = await client.call("hid.key", {"iface": "consumer", "usage": 0xE9})
    assert res["err"] == "E_USB_DOWN" and res["delivery"] == "not_delivered"
    ops = ExecutorOps(client)
    step = await ops.hid_key("volume_up")
    assert step.status == Status.FAILED and step.data["delivery"] == "not_delivered"


@pytest.mark.asyncio
async def test_usb_timeout_is_ambiguous(rig):
    srv, backend, client = rig
    backend.hid_timeout = True
    step = await ExecutorOps(client).hid_key("ok")
    assert step.status == Status.SENT_UNVERIFIED and step.detail.startswith("ambiguous")
    assert step.data["err"] == "E_USB_TIMEOUT"


@pytest.mark.asyncio
async def test_ttl_expiry_and_busy(rig):
    srv, backend, client = rig
    # Occupy the hid queue: 3 keys with 150 ms gaps.
    slow = asyncio.create_task(client.call("hid.seq", {"keys": [[0, 4], [0, 5], [0, 6]], "interval_ms": 150}))
    await asyncio.sleep(0.02)
    expired = await client.call("hid.key", {"usage": 0x52}, ttl_ms=50)
    assert expired["err"] == "E_EXPIRED" and expired["delivery"] == "not_delivered"
    assert (await slow)["r"]["sent"] == 3
    # Fill past depth 32 while the worker is busy.
    slow = asyncio.create_task(client.call("hid.seq", {"keys": [[0, 4], [0, 5]], "interval_ms": 300}))
    await asyncio.sleep(0.02)
    results = await asyncio.gather(*[client.call("hid.key", {"usage": 0x04}, ttl_ms=5000) for _ in range(40)])
    errs = [r.get("err") for r in results]
    assert errs.count("E_BUSY") >= 7
    assert all(r["ok"] for r in results if r.get("err") != "E_BUSY")
    await slow


@pytest.mark.asyncio
async def test_long_press_cap_and_release(rig):
    srv, backend, client = rig
    assert (await client.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 9000}))["err"] == "E_RATE"
    res = await client.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 100})
    assert res["ok"]
    assert hid_log(backend, "kbd")[-1] == "00003e0000000000"
    await asyncio.sleep(0.2)
    assert hid_log(backend, "kbd")[-1] == "0000000000000000"
    # A key held at disconnect is released.
    await client.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 1500})
    await client.close()
    await asyncio.sleep(0.05)
    assert hid_log(backend, "kbd")[-1] == "0000000000000000"
    # up releases immediately
    await client.call("hid.key", {"usage": 0x3E, "action": "down", "hold_ms": 1500})
    await client.call("hid.key", {"usage": 0x3E, "action": "up"})
    assert hid_log(backend, "kbd")[-1] == "0000000000000000"


@pytest.mark.asyncio
async def test_flush(rig):
    srv, backend, client = rig
    slow = asyncio.create_task(client.call("hid.seq", {"keys": [[0, 4], [0, 5]], "interval_ms": 200}))
    await asyncio.sleep(0.02)
    queued = [asyncio.create_task(client.call("hid.key", {"usage": 4}, ttl_ms=5000)) for _ in range(3)]
    await asyncio.sleep(0.02)
    fl = await client.call("flush", {})
    assert fl["ok"] and fl["r"]["dropped"] == 3
    assert all(r["err"] == "E_EXPIRED" for r in await asyncio.gather(*queued))
    await slow


@pytest.mark.asyncio
async def test_mouse_click(rig):
    srv, backend, client = rig
    step = await ExecutorOps(client).hid_mouse(200, 0, click=True)
    assert step.status == Status.SENT_UNVERIFIED
    assert hid_log(backend, "mouse") == ["017f0000", "01490000", "00000000"]


@pytest.mark.asyncio
async def test_cec_rules_and_wake(sock_path):
    backend = MockBackend(tv_power="standby")
    srv = ExecutorServer(backend)
    await srv.start()
    await srv.serve_unix(sock_path)
    client = SocketExecutorClient(sock_path)
    ops = ExecutorOps(client)
    try:
        r = await client.call("cec.tx", {"to": 0, "opcode": 4})
        assert r["err"] == "E_CEC_UNCONFIGURED" and r["delivery"] == "not_delivered"
        r = await client.call("cec.tx", {"to": 15, "opcode": 0x36})
        assert r["err"] == "E_BAD_ARG"
        step = await ops.cec_wake()
        assert step.status == Status.SENT_UNVERIFIED and backend.tv_power == "on"
        assert await ops.usb_state() == "configured"
        assert await ops.cec_power_status() == "on"
        r = await client.call("cec.tx", {"to": 15, "opcode": 0x82, "params": [0x10, 0x00]})
        assert r["err"] == "E_BAD_ARG"          # never claim the screen
        r = await client.call("cec.tx", {"to": 5, "opcode": 0x8F})
        assert r["err"] == "E_CEC_NACK" and r["delivery"] == "ambiguous"
        step = await ops.cec_standby()
        assert step.status == Status.SENT_UNVERIFIED and backend.tv_power == "standby"
        tx = [e for e in backend.log if e.get("op") == "tx" and e["opcode"] == 0x36]
        assert tx and all(e["to"] == 0 for e in tx)
    finally:
        await client.close()
        await srv.close()


@pytest.mark.asyncio
async def test_cec_unregistered_wake_only(rig):
    srv, backend, client = rig

    async def claim_none(type_, osd):   # all playback addresses taken
        backend.cec_claim_requested = True
        return {"la": None, "pa": "1.0.0.0"}
    backend.cec_claim = claim_none
    assert (await client.call("cec.claim", {"type": "playback", "osd_name": "Remote TV"}))["ok"]
    assert (await client.call("cec.tx", {"to": 0, "opcode": 0x8F}))["err"] == "E_CEC_UNCONFIGURED"
    assert (await client.call("cec.tx", {"to": 0, "opcode": 0x04}))["ok"]
    assert backend.log[-1]["frm"] == 15


@pytest.mark.asyncio
async def test_ir(rig):
    srv, backend, client = rig
    ops = ExecutorOps(client)
    backend.set_tv_power("standby")
    step = await ops.ir_key("power_on")
    assert step.status == Status.SENT_UNVERIFIED and backend.tv_power == "on"
    assert backend.log[-1]["code"] == "0xE0E09966" and backend.log[-1]["carrier_hz"] == 38000
    r = await client.call("ir.tx", {"proto": "raw", "us": [100, 200]})
    assert r["err"] == "E_BAD_ARG"
    r = await client.call("ir.tx", {"proto": "raw", "carrier_hz": 36000, "us": [900, 450, 900]})
    assert r["ok"]
    backend.ir_fail = True
    step = await ops.ir_key("mute")
    assert step.status == Status.SENT_UNVERIFIED and step.data["err"] == "E_IR"
    learned = await client.call("ir.learn", {"action": "start", "timeout_ms": 200})
    assert len(learned["r"]["raw"]) == 67


@pytest.mark.asyncio
async def test_events_and_overflow(rig):
    srv, backend, client = rig
    got = []
    client.on_event(lambda ev, d, sub: got.append((ev, d, sub)))
    sub = (await client.subscribe("cec"))["r"]["sub"]
    await client.subscribe("status")
    backend.set_tv_power("standby")
    await asyncio.sleep(0.05)
    evs = [g[0] for g in got]
    assert "cec.rx" in evs and "usb.state" in evs
    cec = next(g for g in got if g[0] == "cec.rx")
    assert cec[1]["opcode"] == 0x36 and cec[2] == sub
    got.clear()
    for i in range(300):
        backend.emit("cec", "cec.rx", {"from": 0, "to": 15, "opcode": 0x36, "params": [], "i": i})
    await asyncio.sleep(0.1)
    assert got[0][0] == "overflow" and got[0][1]["dropped"] == 44
    assert len(got) == 257 and got[-1][1]["i"] == 299


@pytest.mark.asyncio
async def test_ctl_ops(rig):
    srv, backend, client = rig
    assert (await client.call("wol.tx", {"mac": "aa:bb:cc:dd:ee:ff"}))["err"] == "E_UNSUPPORTED"
    assert (await client.call("wol.tx", {"mac": "nope"}))["err"] == "E_BAD_ARG"
    r = await client.call("usb.rebind", {"variant": "none"}, ttl_ms=5000)
    assert r["ok"] and r["r"]["state"] == "not attached"
    assert (await client.call("hid.key", {"usage": 4}))["err"] == "E_USB_DOWN"
    r = await client.call("usb.rebind", {"variant": "kbd+mouse+consumer"})
    assert r["r"]["state"] == "configured"
    assert (await ExecutorOps(client).show_pairing("4821", "https://hub.local/pair#x"))["ok"]
    assert backend.hdmi_mode == "pairing"
    st = await client.call("status.get", {})
    assert st["r"]["usb"]["state"] == "configured" and "queues" in st["r"]
    assert (await client.call("hdmi.set", {"mode": "weird"}))["err"] == "E_BAD_ARG"


@pytest.mark.asyncio
async def test_hid_type_partial_failure(rig):
    srv, backend, client = rig
    ops = ExecutorOps(client)
    step, on_tv = await ops.hid_type("", "hello")
    assert step.status == Status.SENT_UNVERIFIED and on_tv == "hello" and step.data["sent"] == 5
    step, on_tv = await ops.hid_type("hello", "help")
    assert on_tv == "help" and step.data["total"] == 3
    # Fail after 2 more taps (each tap = press + release = 2 writes).
    real = backend.hid_write
    count = {"n": 0}

    async def flaky(iface, report):
        count["n"] += 1
        if count["n"] > 4:
            raise ExecError("E_USB_DOWN", "unplugged")
        await real(iface, report)
    backend.hid_write = flaky
    step, on_tv = await ops.hid_type("help", "helpme")    # exactly 4 writes: still fine
    assert step.status == Status.SENT_UNVERIFIED and step.data["sent"] == 2 and on_tv == "helpme"
    count["n"] = 0
    step, on_tv = await ops.hid_type("help", "he!!!")   # 2 backspaces, then 3 chars; fails after 2 keys
    assert on_tv == "he" and step.data["sent"] == 2 and step.data["total"] == 5
    assert step.status == Status.FAILED and "typed 2 of 5" in step.detail
    step, on_tv = await ops.hid_type("x", "café")
    assert step.status == Status.FAILED and on_tv == "x"


@pytest.mark.asyncio
async def test_client_reconnect_and_null(sock_path):
    client = SocketExecutorClient(sock_path, connect_timeout=0.5)
    r = await client.call("hid.key", {"usage": 4})
    assert r["err"] == "E_CONN" and r["delivery"] == "not_delivered"
    assert (await client.capabilities())["kbd"] is False
    backend = MockBackend(tv_power="on")
    srv = ExecutorServer(backend)
    await srv.start()
    await srv.serve_unix(sock_path)
    assert (await client.call("hid.key", {"usage": 4}))["ok"]
    await srv.close()
    await asyncio.sleep(0.05)
    r = await client.call("hid.key", {"usage": 4})
    assert not r["ok"]
    srv = ExecutorServer(backend)
    await srv.start()
    await srv.serve_unix(sock_path)
    assert (await client.call("hid.key", {"usage": 4}))["ok"]
    await client.close()
    await srv.close()
    null = NullExecutorClient()
    assert (await null.call("hid.key", {}))["delivery"] == "not_delivered"
    step = await ExecutorOps(null).hid_key("up")
    assert step.status == Status.UNSUPPORTED


@pytest.mark.asyncio
async def test_cli_mock_daemon(sock_path):
    log = sock_path + ".jsonl"
    proc = await asyncio.create_subprocess_exec(
        sys.executable, "-m", "remotetv_exec", "--mock", "--socket", sock_path,
        "--mock-tv-power", "on", "--mock-log", log, cwd=str(HUB),
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
    try:
        line = await asyncio.wait_for(proc.stdout.readline(), 10)
        assert b"backend=mock" in line
        client = SocketExecutorClient(sock_path)
        assert (await ExecutorOps(client).hid_key("KEY_HOME")).status == Status.SENT_UNVERIFIED
        await client.close()
        entries = [json.loads(x) for x in Path(log).read_text().splitlines()]
        assert entries[0]["report"] == "00003e0000000000"
    finally:
        proc.send_signal(signal.SIGTERM)
        await asyncio.wait_for(proc.wait(), 10)
