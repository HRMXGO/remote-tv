"""Minimal executor-link client for conformance tests (plan v4 8.4 + 5.10).

Targets:
  unix:/tmp/rtv-executor.sock      the Python executor (hub/remotetv_exec), the oracle
  tcp://127.0.0.1:7878             plain TCP (hostsim --plain only)
  tls://192.168.1.40:7878          the gadget: TLS, server key pinned by SPKI SHA-256

Client authentication (gadget, docs/impl2/NOTES.md "dongle"): `hello` carries
  kid, nonce (16..128 chars) and auth = hex HMAC-SHA256(key, "rtv-exec-hello-v1|" + kid + "|" + nonce).
Stdlib only.
"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import itertools
import json
import os
import ssl
import struct
from dataclasses import dataclass, field
from typing import Any

MAX_FRAME = 16 * 1024


class PinMismatch(Exception):
    pass


# ---------------------------------------------------------------- tiny DER walker

def _tlv(buf: bytes, off: int) -> tuple[int, int, int, int]:
    """Return (tag, header_len, body_len, next_offset) for the TLV at off."""
    tag = buf[off]
    ln = buf[off + 1]
    hl = 2
    if ln & 0x80:
        n = ln & 0x7F
        ln = int.from_bytes(buf[off + 2:off + 2 + n], "big")
        hl = 2 + n
    return tag, hl, ln, off + hl + ln


def spki_der(cert_der: bytes) -> bytes:
    """SubjectPublicKeyInfo of an X.509 certificate (DER)."""
    _, hl, _, _ = _tlv(cert_der, 0)            # Certificate
    tbs = hl
    _, thl, _, _ = _tlv(cert_der, tbs)          # tbsCertificate
    off = tbs + thl
    tag, _, _, nxt = _tlv(cert_der, off)
    if tag == 0xA0:                             # [0] version
        off = nxt
    for _ in range(5):                          # serial, sigalg, issuer, validity, subject
        _, _, _, off = _tlv(cert_der, off)
    _, _, _, end = _tlv(cert_der, off)
    return cert_der[off:end]


def spki_sha256(cert_der: bytes) -> str:
    return hashlib.sha256(spki_der(cert_der)).hexdigest()


def hello_auth(key: bytes, kid: str, nonce: str) -> str:
    return hmac.new(key, f"rtv-exec-hello-v1|{kid}|{nonce}".encode(), hashlib.sha256).hexdigest()


def encode(obj: Any) -> bytes:
    body = obj if isinstance(obj, bytes) else json.dumps(obj, separators=(",", ":")).encode()
    return struct.pack(">I", len(body)) + body


@dataclass
class Target:
    url: str
    pin: str | None = None
    kid: str | None = None
    key: bytes | None = None

    @classmethod
    def from_env(cls) -> "Target":
        key = os.environ.get("RTV_KEY")
        return cls(os.environ.get("RTV_TARGET", "unix:/tmp/rtv-executor.sock"),
                   os.environ.get("RTV_PIN") or None, os.environ.get("RTV_KID") or None,
                   bytes.fromhex(key) if key else None)

    @property
    def kind(self) -> str:
        return self.url.split(":", 1)[0]

    async def open_stream(self):
        if self.kind == "unix":
            return await asyncio.open_unix_connection(self.url[5:])
        hostport = self.url.split("://", 1)[1]
        host, port = hostport.rsplit(":", 1)
        if self.kind == "tcp":
            return await asyncio.open_connection(host, int(port))
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE          # trust comes from the pin below
        r, w = await asyncio.open_connection(host, int(port), ssl=ctx, server_hostname=host)
        der = w.get_extra_info("ssl_object").getpeercert(binary_form=True)
        got = spki_sha256(der)
        if self.pin and got != self.pin.lower():
            w.close()
            raise PinMismatch(f"pinned {self.pin}, got {got}")
        return r, w


@dataclass
class Conn:
    target: Target
    r: asyncio.StreamReader | None = None
    w: asyncio.StreamWriter | None = None
    seq: int = 0
    hello: dict = field(default_factory=dict)
    events: list = field(default_factory=list)
    closed: bool = False
    _pending: dict = field(default_factory=dict)
    _ids: Any = field(default_factory=lambda: itertools.count(1))
    _reader: asyncio.Task | None = None
    _hb: asyncio.Task | None = None
    _evt: asyncio.Event = field(default_factory=asyncio.Event)

    # -------- raw mode (no reader task): for protocol-violation tests
    async def open_raw(self, attempts: int = 4) -> "Conn":
        # The gadget refuses connections above its cap (3) by closing them; a
        # connection closed a moment ago may still count, so retry briefly.
        for i in range(attempts):
            try:
                self.r, self.w = await self.target.open_stream()
                return self
            except (ConnectionError, ssl.SSLError, OSError):
                if i == attempts - 1:
                    raise
                await asyncio.sleep(0.25)
        return self

    async def send(self, obj: Any) -> None:
        self.w.write(encode(obj))
        await self.w.drain()

    async def recv(self, timeout: float = 5.0) -> dict | None:
        """Next frame, or None at EOF."""
        try:
            hdr = await asyncio.wait_for(self.r.readexactly(4), timeout)
        except asyncio.IncompleteReadError:
            return None
        (n,) = struct.unpack(">I", hdr)
        return json.loads(await asyncio.wait_for(self.r.readexactly(n), timeout))

    def hello_args(self, nonce: str | None = None, **over) -> dict:
        nonce = nonce or os.urandom(12).hex()
        a: dict[str, Any] = {"proto": [1], "nonce": nonce}
        if self.target.key and self.target.kid:
            a["kid"] = self.target.kid
            a["auth"] = hello_auth(self.target.key, self.target.kid, nonce)
        a.update(over)
        return a

    def req(self, op: str, a: dict | None = None, ttl_ms: int | None = None, rid: Any = None) -> dict:
        self.seq += 1
        f = {"k": "req", "id": rid if rid is not None else f"c{next(self._ids)}", "seq": self.seq, "op": op,
             "a": a or {}}
        if ttl_ms is not None:
            f["ttl_ms"] = ttl_ms
        return f

    # -------- managed mode
    async def open(self, heartbeat: bool = True) -> "Conn":
        await self.open_raw()
        self._reader = asyncio.create_task(self._read_loop())
        res = await self.call("hello", self.hello_args())
        if not res.get("ok"):
            raise RuntimeError(f"hello failed: {res}")
        self.hello = res["r"]
        if heartbeat:
            self._hb = asyncio.create_task(self._heartbeat())
        return self

    async def _read_loop(self) -> None:
        try:
            while True:
                f = await self.recv(timeout=3600)
                if f is None:
                    break
                if f.get("k") == "evt":
                    self.events.append(f)
                    self._evt.set()
                    continue
                fut = self._pending.pop(json.dumps(f.get("id")), None)
                if fut and not fut.done():
                    fut.set_result(f)
        except (ConnectionError, asyncio.IncompleteReadError, OSError, ssl.SSLError):
            pass
        finally:
            self.closed = True
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_result({"ok": False, "err": "E_CONN", "msg": "connection lost"})
            self._pending.clear()

    async def _heartbeat(self) -> None:
        # 5.10: the brain sends a heartbeat every 200 ms; we keep it up all the time.
        while not self.closed:
            await asyncio.sleep(0.2)
            if self.closed:
                break
            try:
                await self.call("heartbeat", timeout=2)
            except Exception:
                break

    async def call(self, op: str, a: dict | None = None, ttl_ms: int | None = None, timeout: float = 15,
                   rid: Any = None) -> dict:
        if self.closed:
            return {"ok": False, "err": "E_CONN", "msg": "closed"}
        f = self.req(op, a, ttl_ms, rid)
        fut = asyncio.get_running_loop().create_future()
        self._pending[json.dumps(f["id"])] = fut
        try:
            await self.send(f)
        except (ConnectionError, OSError) as e:
            self._pending.pop(json.dumps(f["id"]), None)
            return {"ok": False, "err": "E_CONN", "msg": str(e)}
        return await asyncio.wait_for(fut, timeout)

    async def wait_events(self, n: int, timeout: float = 5) -> list:
        end = asyncio.get_running_loop().time() + timeout
        while len(self.events) < n:
            left = end - asyncio.get_running_loop().time()
            if left <= 0:
                break
            self._evt.clear()
            try:
                await asyncio.wait_for(self._evt.wait(), left)
            except asyncio.TimeoutError:
                break
        return self.events

    async def close(self) -> None:
        self.closed = True
        for t in (self._hb, self._reader):
            if t:
                t.cancel()
        if self.w:
            self.w.close()
            try:
                await self.w.wait_closed()
            except Exception:
                pass
