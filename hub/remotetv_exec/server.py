"""Executor daemon core (plan 8.4, 5.4, 5.6, 5.9).

Protocol rules live here, hardware access in a Backend:
- frames: req/res/evt; `seq` strictly increasing per connection (E_SEQ);
  `hello` must be the first frame (E_PROTO otherwise).
- one FIFO queue per channel (hid, cec, ir, ctl), depth 32 (E_BUSY when full);
  `ttl_ms` counted from `rx_us` on this process's monotonic clock; expired at
  dequeue -> E_EXPIRED, not performed.
- key rate and hold caps enforced here whatever the brain asks (E_RATE).
- CEC safety: no Standby to broadcast; Active Source / Request Active Source
  refused unless allowed; with no logical address only the wake message to the
  TV, and only after `cec.claim` was requested (E_CEC_UNCONFIGURED).
- every disconnect and every `flush` releases all keys.
- events: per-subscription 256-event buffer, drop-oldest, `overflow` event.
"""
from __future__ import annotations

import asyncio
import collections
import contextlib
import grp
import logging
import os
from dataclasses import dataclass, field
from typing import Any

from . import hid as hidrep
from .backends.base import Backend
from .ir import SAMSUNG_CARRIER_HZ, SAMSUNG_DUTY_PCT, parse_code, samsung32
from .protocol import (E_BAD_ARG, E_BUSY, E_CEC_UNCONFIGURED, E_EXPIRED, E_INTERNAL,
                       E_PROTO, E_RATE, E_SEQ, E_UNSUPPORTED, SUPPORTED_PROTOS,
                       ExecError, FrameError, encode_frame, now_us, read_frame)

log = logging.getLogger("remotetv_exec")

QUEUE_DEPTH = 32
EVENT_BUFFER = 256
DEFAULT_TTL_MS = 1500
TAP_MS = 30                     # press-to-release time of a tap
HID_VARIANTS = ("kbd+mouse+consumer", "mouse+consumer", "none")
HDMI_MODES = ("pairing", "dark", "blank", "off")

CEC_WAKE = {(0x04, ()), (0x0D, ()), (0x44, (0x6D,)), (0x44, (0x40,))}
CEC_STANDBY = 0x36
CEC_DENY_DEFAULT = frozenset({0x82, 0x85})   # Active Source, Request Active Source (5.4 rules 3-4)

OP_CHANNEL = {
    "hid.key": "hid", "hid.seq": "hid", "hid.mouse": "hid",
    "cec.claim": "cec", "cec.release": "cec", "cec.tx": "cec",
    "ir.tx": "ir", "ir.learn": "ir",
    "wol.tx": "ctl", "usb.rebind": "ctl", "hdmi.set": "ctl", "hdmi.show": "ctl",
}
INLINE_OPS = {"hello", "status.get", "status.subscribe", "cec.subscribe", "heartbeat",
              "flush", "hid.release_all"}


@dataclass
class Limits:
    max_key_hz: int = 25
    max_hold_ms: int = 5000
    max_seq: int = 64

    def as_dict(self) -> dict[str, int]:
        return {"max_key_hz": self.max_key_hz, "max_hold_ms": self.max_hold_ms,
                "max_seq": self.max_seq}


@dataclass
class _Sub:
    sub: int
    kind: str
    buf: collections.deque = field(default_factory=lambda: collections.deque(maxlen=EVENT_BUFFER))
    n: int = 0
    dropped: int = 0


class _Conn:
    _ids = 0

    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        _Conn._ids += 1
        self.cid = _Conn._ids
        self.reader = reader
        self.writer = writer
        self.last_seq: int | None = None
        self.hello = False
        self.closed = False
        self.subs: dict[int, _Sub] = {}
        self.evt_flag = asyncio.Event()
        self.wlock = asyncio.Lock()

    async def send(self, obj: dict[str, Any]) -> None:
        if self.closed:
            return
        try:
            async with self.wlock:
                self.writer.write(encode_frame(obj))
                await self.writer.drain()
        except (ConnectionError, RuntimeError, OSError):
            self.closed = True


@dataclass
class _Item:
    conn: _Conn
    rid: Any
    op: str
    a: dict[str, Any]
    rx_us: int
    ttl_ms: int


def _int(a: dict[str, Any], key: str, default: Any = ..., lo: int | None = None,
         hi: int | None = None) -> int:
    if key not in a or a[key] is None:
        if default is ...:
            raise ExecError(E_BAD_ARG, f"missing {key}")
        return default
    v = a[key]
    if isinstance(v, str):
        try:
            v = int(v, 0)
        except ValueError as e:
            raise ExecError(E_BAD_ARG, f"{key} not an integer") from e
    if isinstance(v, bool) or not isinstance(v, int):
        raise ExecError(E_BAD_ARG, f"{key} not an integer")
    if (lo is not None and v < lo) or (hi is not None and v > hi):
        raise ExecError(E_BAD_ARG, f"{key} out of range")
    return v


class ExecutorServer:
    def __init__(self, backend: Backend, *, limits: Limits | None = None,
                 cec_allow: set[int] | None = None) -> None:
        self.backend = backend
        self.limits = limits or Limits()
        self.cec_deny = set(CEC_DENY_DEFAULT) - set(cec_allow or ())
        self.queues: dict[str, asyncio.Queue[_Item]] = {
            ch: asyncio.Queue(maxsize=QUEUE_DEPTH) for ch in ("hid", "cec", "ir", "ctl")}
        self.conns: set[_Conn] = set()
        self._workers: list[asyncio.Task] = []
        self._server: asyncio.AbstractServer | None = None
        self._next_sub = 0
        self._hid_lock = asyncio.Lock()
        self._last_press: dict[str, float] = {}
        self._held: dict[tuple[str, int], asyncio.Task] = {}
        self.cec_la: int | None = None
        self.cec_claim_requested = False
        backend.set_event_sink(self._on_backend_event)

    # ---------- lifecycle
    async def start(self) -> None:
        await self.backend.start()
        loop = asyncio.get_running_loop()
        for ch, q in self.queues.items():
            self._workers.append(loop.create_task(self._worker(ch, q), name=f"exec-{ch}"))

    async def serve_unix(self, path: str, *, mode: int = 0o660, group: str | None = None) -> None:
        with contextlib.suppress(FileNotFoundError):
            os.unlink(path)
        os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        self._server = await asyncio.start_unix_server(self._handle, path=path)
        os.chmod(path, mode)
        if group:
            os.chown(path, -1, grp.getgrnam(group).gr_gid)
        log.info("executor listening on %s (backend=%s)", path, self.backend.name)

    async def close(self) -> None:
        if self._server:
            self._server.close()
        for c in list(self.conns):
            c.closed = True
            with contextlib.suppress(Exception):
                c.writer.close()
        if self._server:
            with contextlib.suppress(Exception):
                await asyncio.wait_for(self._server.wait_closed(), 2)
        await self._release_all()
        for t in self._workers:
            t.cancel()
        for t in self._workers:
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await t
        await self.backend.stop()

    # ---------- connections
    async def _handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        conn = _Conn(reader, writer)
        self.conns.add(conn)
        evt_task = asyncio.create_task(self._event_pump(conn))
        try:
            while not conn.closed:
                try:
                    frame = await read_frame(reader)
                except FrameError as e:
                    await conn.send({"k": "res", "id": None, "ok": False, "rx_us": now_us(),
                                     "done_us": now_us(), "err": E_PROTO, "msg": str(e)})
                    break
                if frame is None:
                    break
                await self._on_frame(conn, frame)
        except (ConnectionError, OSError):
            pass
        finally:
            conn.closed = True
            self.conns.discard(conn)
            evt_task.cancel()
            with contextlib.suppress(Exception):
                writer.close()
            # 8.4: hid.release_all also runs on every disconnect
            await self._release_all()

    async def _reply(self, conn: _Conn, rid: Any, rx_us: int, *, r: dict[str, Any] | None = None,
                     err: str | None = None, msg: str = "") -> None:
        frame: dict[str, Any] = {"k": "res", "id": rid, "ok": err is None, "rx_us": rx_us,
                                 "done_us": now_us()}
        if err is None:
            frame["r"] = r or {}
        else:
            frame["err"] = err
            frame["msg"] = msg
            if r:
                frame["r"] = r
        await conn.send(frame)

    async def _on_frame(self, conn: _Conn, f: dict[str, Any]) -> None:
        rx = now_us()
        rid = f.get("id")
        if f.get("k") != "req" or not isinstance(f.get("op"), str) or rid is None:
            await self._reply(conn, rid, rx, err=E_PROTO, msg="expected a req frame with id and op")
            return
        seq = f.get("seq")
        if isinstance(seq, bool) or not isinstance(seq, int) or (
                conn.last_seq is not None and seq <= conn.last_seq):
            await self._reply(conn, rid, rx, err=E_SEQ, msg=f"seq {seq!r} not above {conn.last_seq}")
            return
        conn.last_seq = seq
        op = f["op"]
        a = f.get("a") or {}
        if not isinstance(a, dict):
            await self._reply(conn, rid, rx, err=E_BAD_ARG, msg="a must be an object")
            return
        if not conn.hello and op != "hello":
            await self._reply(conn, rid, rx, err=E_PROTO, msg="hello must be the first frame")
            return
        ttl = f.get("ttl_ms", DEFAULT_TTL_MS)
        if isinstance(ttl, bool) or not isinstance(ttl, int) or ttl <= 0:
            await self._reply(conn, rid, rx, err=E_BAD_ARG, msg="bad ttl_ms")
            return
        if op in INLINE_OPS:
            try:
                r = await self._inline(conn, op, a)
                await self._reply(conn, rid, rx, r=r)
            except ExecError as e:
                await self._reply(conn, rid, rx, err=e.code, msg=e.msg)
            except Exception as e:   # pragma: no cover
                log.exception("inline op %s failed", op)
                await self._reply(conn, rid, rx, err=E_INTERNAL, msg=repr(e))
            return
        ch = OP_CHANNEL.get(op)
        if ch is None:
            await self._reply(conn, rid, rx, err=E_UNSUPPORTED, msg=f"unknown op {op}")
            return
        try:
            self.queues[ch].put_nowait(_Item(conn, rid, op, a, rx, ttl))
        except asyncio.QueueFull:
            await self._reply(conn, rid, rx, err=E_BUSY, msg=f"{ch} queue full")

    # ---------- inline ops
    async def _inline(self, conn: _Conn, op: str, a: dict[str, Any]) -> dict[str, Any]:
        if op == "hello":
            theirs = a.get("proto") or [1]
            if isinstance(theirs, int):
                theirs = [theirs]
            common = sorted(set(theirs) & set(SUPPORTED_PROTOS))
            if not common:
                raise ExecError(E_PROTO, f"no common protocol version (we speak {SUPPORTED_PROTOS})")
            conn.hello = True
            return {"proto": common[-1], "caps": self.backend.caps(),
                    "limits": self.limits.as_dict(), "clock_us": now_us(),
                    "backend": self.backend.name, "nonce": a.get("nonce")}
        if op == "status.get":
            st = await self.backend.status()
            st["queues"] = {ch: q.qsize() for ch, q in self.queues.items()}
            st.setdefault("cec", {})["la"] = self.cec_la
            return st
        if op in ("status.subscribe", "cec.subscribe"):
            self._next_sub += 1
            kind = "status" if op == "status.subscribe" else "cec"
            conn.subs[self._next_sub] = _Sub(self._next_sub, kind)
            return {"sub": self._next_sub}
        if op == "heartbeat":
            return {}
        if op == "flush":
            dropped = await self._flush()
            return {"dropped": dropped}
        if op == "hid.release_all":
            await self._release_all()
            return {}
        raise ExecError(E_UNSUPPORTED, op)  # pragma: no cover

    async def _flush(self) -> int:
        dropped = 0
        for q in self.queues.values():
            while True:
                try:
                    it = q.get_nowait()
                except asyncio.QueueEmpty:
                    break
                q.task_done()
                dropped += 1
                await self._reply(it.conn, it.rid, it.rx_us, err=E_EXPIRED, msg="flushed")
        await self._release_all()
        return dropped

    async def _release_all(self) -> None:
        for t in list(self._held.values()):
            t.cancel()
        self._held.clear()
        if not self.backend.caps().get("kbd"):
            return
        async with self._hid_lock:
            for iface, rel in (("kbd", hidrep.KBD_RELEASE), ("consumer", hidrep.CONSUMER_RELEASE),
                               ("mouse", bytes(4))):
                with contextlib.suppress(Exception):
                    if await self.backend.usb_state() == "configured":
                        await self.backend.hid_write(iface, rel)

    # ---------- events
    def _on_backend_event(self, kind: str, ev: str, d: dict[str, Any]) -> None:
        for c in list(self.conns):
            for s in c.subs.values():
                if s.kind != kind:
                    continue
                if len(s.buf) == EVENT_BUFFER:
                    s.dropped += 1
                s.buf.append((ev, d, now_us()))
                c.evt_flag.set()

    async def _event_pump(self, conn: _Conn) -> None:
        while not conn.closed:
            await conn.evt_flag.wait()
            conn.evt_flag.clear()
            for s in list(conn.subs.values()):
                if s.dropped:
                    s.n += 1
                    dropped, s.dropped = s.dropped, 0
                    await conn.send({"k": "evt", "sub": s.sub, "n": s.n, "t_us": now_us(),
                                     "ev": "overflow", "d": {"dropped": dropped}})
                while s.buf:
                    ev, d, t = s.buf.popleft()
                    s.n += 1
                    await conn.send({"k": "evt", "sub": s.sub, "n": s.n, "t_us": t, "ev": ev, "d": d})

    # ---------- workers
    async def _worker(self, ch: str, q: asyncio.Queue[_Item]) -> None:
        while True:
            it = await q.get()
            try:
                if it.conn.closed:
                    continue
                if now_us() - it.rx_us > it.ttl_ms * 1000:
                    await self._reply(it.conn, it.rid, it.rx_us, err=E_EXPIRED,
                                      msg=f"ttl {it.ttl_ms} ms passed before execution")
                    continue
                try:
                    r = await self._perform(it.op, it.a)
                    await self._reply(it.conn, it.rid, it.rx_us, r=r)
                except ExecError as e:
                    await self._reply(it.conn, it.rid, it.rx_us, err=e.code, msg=e.msg,
                                      r=getattr(e, "r", None))
                except Exception as e:
                    log.exception("op %s failed", it.op)
                    await self._reply(it.conn, it.rid, it.rx_us, err=E_INTERNAL, msg=repr(e))
            finally:
                q.task_done()

    async def _perform(self, op: str, a: dict[str, Any]) -> dict[str, Any]:
        h = getattr(self, "_op_" + op.replace(".", "_"))
        return await h(a)

    def _need(self, cap: str) -> None:
        if not self.backend.caps().get(cap):
            raise ExecError(E_UNSUPPORTED, f"no {cap} on this executor")

    # HID ------------------------------------------------------------
    async def _pace(self, iface: str) -> None:
        loop = asyncio.get_running_loop()
        gap = 1.0 / max(1, self.limits.max_key_hz)
        last = self._last_press.get(iface)
        if last is not None:
            wait = last + gap - loop.time()
            if wait > 0:
                await asyncio.sleep(wait)
        self._last_press[iface] = loop.time()

    async def _tap(self, iface: str, usage: int, mods: int) -> None:
        press = hidrep.consumer_press(usage) if iface == "consumer" else hidrep.kbd_press(usage, mods)
        rel = hidrep.CONSUMER_RELEASE if iface == "consumer" else hidrep.KBD_RELEASE
        await self._pace(iface)
        async with self._hid_lock:
            await self.backend.hid_write(iface, press)
        await asyncio.sleep(TAP_MS / 1000)
        async with self._hid_lock:
            await self.backend.hid_write(iface, rel)

    @staticmethod
    def _key_iface(a: dict[str, Any]) -> str:
        iface = a.get("iface", "kbd")
        if iface not in ("kbd", "consumer"):
            raise ExecError(E_BAD_ARG, "iface must be kbd or consumer")
        return iface

    async def _op_hid_key(self, a: dict[str, Any]) -> dict[str, Any]:
        iface = self._key_iface(a)
        self._need(iface)
        usage = _int(a, "usage", lo=0, hi=0xFFFF if iface == "consumer" else 0xFF)
        mods = _int(a, "mods", 0, lo=0, hi=0xFF)
        action = a.get("action", "tap")
        if action == "tap":
            await self._tap(iface, usage, mods)
        elif action == "down":
            hold = _int(a, "hold_ms", lo=1)
            if hold > self.limits.max_hold_ms:
                raise ExecError(E_RATE, f"hold_ms above max_hold_ms {self.limits.max_hold_ms}")
            press = hidrep.consumer_press(usage) if iface == "consumer" else hidrep.kbd_press(usage, mods)
            await self._pace(iface)
            async with self._hid_lock:
                await self.backend.hid_write(iface, press)
            key = (iface, usage)
            old = self._held.pop(key, None)
            if old:
                old.cancel()
            self._held[key] = asyncio.create_task(self._auto_release(key, hold))
        elif action == "up":
            t = self._held.pop((iface, usage), None)
            if t:
                t.cancel()
            await self._release_iface(iface)
        else:
            raise ExecError(E_BAD_ARG, "action must be tap, down or up")
        return {}

    async def _release_iface(self, iface: str) -> None:
        rel = hidrep.CONSUMER_RELEASE if iface == "consumer" else hidrep.KBD_RELEASE
        async with self._hid_lock:
            await self.backend.hid_write(iface, rel)

    async def _auto_release(self, key: tuple[str, int], hold_ms: int) -> None:
        await asyncio.sleep(hold_ms / 1000)
        if self._held.get(key) is asyncio.current_task():
            del self._held[key]
        with contextlib.suppress(Exception):
            await self._release_iface(key[0])

    async def _op_hid_seq(self, a: dict[str, Any]) -> dict[str, Any]:
        iface = self._key_iface(a)
        self._need(iface)
        keys = a.get("keys")
        if not isinstance(keys, list) or not keys:
            raise ExecError(E_BAD_ARG, "keys must be a non-empty list")
        if len(keys) > self.limits.max_seq:
            raise ExecError(E_BAD_ARG, f"at most {self.limits.max_seq} keys")
        pairs: list[tuple[int, int]] = []
        for k in keys:
            if isinstance(k, dict):
                pairs.append((_int(k, "mods", 0, lo=0, hi=0xFF), _int(k, "usage", lo=0, hi=0xFFFF)))
            elif isinstance(k, (list, tuple)) and len(k) == 2:
                pairs.append((_int({"m": k[0]}, "m", lo=0, hi=0xFF), _int({"u": k[1]}, "u", lo=0, hi=0xFFFF)))
            else:
                raise ExecError(E_BAD_ARG, "each key is [mods, usage] or {mods, usage}")
        interval = _int(a, "interval_ms", 0, lo=0, hi=2000)
        sent = 0
        for mods, usage in pairs:
            try:
                await self._tap(iface, usage, mods)
            except ExecError as e:
                e.r = {"sent": sent}    # type: ignore[attr-defined]
                raise
            sent += 1
            if interval and sent < len(pairs):
                await asyncio.sleep(interval / 1000)
        return {"sent": sent}

    async def _op_hid_mouse(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("mouse")
        dx = _int(a, "dx", 0, lo=-4096, hi=4096)
        dy = _int(a, "dy", 0, lo=-4096, hi=4096)
        wheel = _int(a, "wheel", 0, lo=-64, hi=64)
        buttons = _int(a, "buttons", 0, lo=0, hi=7)
        async with self._hid_lock:
            for rep in hidrep.mouse_reports(dx, dy, wheel, buttons):
                await self.backend.hid_write("mouse", rep)
            if buttons:   # a click: buttons are never left down
                await asyncio.sleep(TAP_MS / 1000)
                await self.backend.hid_write("mouse", bytes(4))
        return {}

    # CEC ------------------------------------------------------------
    async def _op_cec_claim(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("cec")
        if a.get("type", "playback") != "playback":
            raise ExecError(E_BAD_ARG, "type must be playback")
        osd = str(a.get("osd_name", "Remote TV"))[:14]
        self.cec_claim_requested = True
        r = await self.backend.cec_claim("playback", osd)
        self.cec_la = r.get("la")
        return r

    async def _op_cec_release(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("cec")
        await self.backend.cec_release()
        self.cec_la = None
        self.cec_claim_requested = False
        return {}

    async def _op_cec_tx(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("cec")
        to = _int(a, "to", lo=0, hi=15)
        opcode = _int(a, "opcode", lo=0, hi=0xFF)
        params = a.get("params") or []
        if not isinstance(params, list) or len(params) > 14:
            raise ExecError(E_BAD_ARG, "params must be a list of at most 14 bytes")
        params = [_int({"p": p}, "p", lo=0, hi=0xFF) for p in params]
        reply_opcode = _int(a, "reply_opcode", None, lo=0, hi=0xFF)
        timeout_ms = _int(a, "timeout_ms", 1000, lo=1, hi=5000)
        if opcode == CEC_STANDBY and to == 15:
            raise ExecError(E_BAD_ARG, "Standby is addressed to the TV only, never broadcast (5.4 rule 5)")
        if opcode in self.cec_deny:
            raise ExecError(E_BAD_ARG, f"opcode 0x{opcode:02X} disabled on this hub (5.4 rules 3-4)")
        unregistered = False
        if self.cec_la is None:
            is_wake = to == 0 and (opcode, tuple(params)) in CEC_WAKE
            if not (is_wake and self.cec_claim_requested):
                raise ExecError(E_CEC_UNCONFIGURED,
                                "no logical address held; only the wake message after cec.claim")
            unregistered = True
        reply = await self.backend.cec_tx(unregistered, to, opcode, params, reply_opcode, timeout_ms)
        return {"reply": reply} if reply is not None else {}

    # IR -------------------------------------------------------------
    async def _op_ir_tx(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("ir_tx")
        proto = a.get("proto", "samsung32" if "code" in a else "raw")
        if proto == "samsung32":
            try:
                code = parse_code(a["code"])
            except (KeyError, ValueError, AttributeError) as e:
                raise ExecError(E_BAD_ARG, "samsung32 needs a hex code like 0xE0E09966") from e
            repeat = _int(a, "repeat", 0, lo=0, hi=10)
            try:
                us = samsung32(code, repeat)
            except ValueError as e:
                raise ExecError(E_BAD_ARG, str(e)) from e
            carrier, duty = SAMSUNG_CARRIER_HZ, SAMSUNG_DUTY_PCT
        elif proto == "raw":
            carrier = _int(a, "carrier_hz", 38000, lo=20000, hi=60000)
            duty = _int(a, "duty_pct", 33, lo=10, hi=70)
            us = a.get("us")
            if not isinstance(us, list) or not us or len(us) > 1024 or len(us) % 2 == 0:
                raise ExecError(E_BAD_ARG, "us must be an odd-length list (mark first and last), at most 1024")
            us = [_int({"d": d}, "d", lo=1, hi=200_000) for d in us]
        else:
            raise ExecError(E_BAD_ARG, "proto must be samsung32 or raw")
        await self.backend.ir_tx(carrier, duty, us)
        return {}

    async def _op_ir_learn(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("ir_rx")
        if a.get("action", "start") != "start":
            return {}
        timeout = _int(a, "timeout_ms", 5000, lo=100, hi=30000)
        raw = await self.backend.ir_learn(timeout)
        return {"raw": raw}

    # ctl ------------------------------------------------------------
    async def _op_wol_tx(self, a: dict[str, Any]) -> dict[str, Any]:
        mac = str(a.get("mac", ""))
        hexmac = mac.replace(":", "").replace("-", "")
        if len(hexmac) != 12:
            raise ExecError(E_BAD_ARG, "mac must be 6 bytes")
        try:
            bytes.fromhex(hexmac)
        except ValueError as e:
            raise ExecError(E_BAD_ARG, "mac must be hex") from e
        self._need("wol")
        await self.backend.wol_tx(mac, _int(a, "count", 3, lo=1, hi=10),
                                  _int(a, "interval_ms", 100, lo=0, hi=1000))
        return {}

    async def _op_usb_rebind(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("usb_rebind")
        variant = a.get("variant")
        if variant not in HID_VARIANTS:
            raise ExecError(E_BAD_ARG, f"variant must be one of {HID_VARIANTS}")
        await self._release_all()
        return {"state": await self.backend.usb_rebind(variant)}

    async def _op_hdmi_set(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("hdmi_out")
        mode = a.get("mode")
        if mode not in HDMI_MODES:
            raise ExecError(E_BAD_ARG, f"mode must be one of {HDMI_MODES}")
        return {"mode": await self.backend.hdmi_set(mode)}

    async def _op_hdmi_show(self, a: dict[str, Any]) -> dict[str, Any]:
        self._need("hdmi_out")
        title = str(a.get("title", "Remote TV"))[:64]
        code = str(a.get("code", ""))[:16]
        qr = str(a.get("qr_text", ""))[:512]
        await self.backend.hdmi_show(title, code, qr)
        return {}
