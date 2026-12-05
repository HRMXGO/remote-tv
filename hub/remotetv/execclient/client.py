"""Brain-side executor client (plan 8.4). Implements interfaces.ExecutorClient.

`call()` never raises for executor or transport failures. It returns a dict:

  {"ok": True,  "r": {...}, "rx_us": int, "done_us": int, "delivery": "done"}
  {"ok": False, "err": "E_USB_DOWN", "msg": "...", "r": {...}?,
   "delivery": "not_delivered" | "ambiguous"}

`delivery == "not_delivered"` means the action provably did not reach the TV,
so the router may try another channel even for a relative action (plan 4.6).
Transport errors: E_CONN (could not connect / not written -> not_delivered;
lost after writing -> ambiguous), E_TIMEOUT (no reply in time -> ambiguous).
"""
from __future__ import annotations

import asyncio
import contextlib
import itertools
import json
import logging
import os
import struct
from typing import Any, Callable

log = logging.getLogger("remotetv.execclient")

PROTO_VERSIONS = [1]
MAX_FRAME = 16 * 1024
NOT_DELIVERED = frozenset({
    "E_PROTO", "E_BAD_ARG", "E_EXPIRED", "E_SEQ", "E_BUSY", "E_RATE", "E_UNSUPPORTED",
    "E_USB_DOWN", "E_CEC_UNCONFIGURED", "E_PRIV",
})
NO_CAPS = {"kbd": False, "mouse": False, "consumer": False, "cec": False, "ir_tx": False,
           "ir_rx": False, "wol": False, "hdmi_out": False, "usb_rebind": False}

EventHandler = Callable[[str, dict[str, Any], int], Any]    # (ev, d, sub)


def delivery_of(err: str | None) -> str:
    if err is None:
        return "done"
    return "not_delivered" if err in NOT_DELIVERED else "ambiguous"


def _fail(err: str, msg: str, delivery: str | None = None) -> dict[str, Any]:
    return {"ok": False, "err": err, "msg": msg, "delivery": delivery or delivery_of(err)}


def _expected_exec_s(op: str, args: dict[str, Any]) -> float:
    if op == "hid.seq":
        keys = args.get("keys") or []
        return len(keys) * (0.1 + (args.get("interval_ms") or 0) / 1000)
    if op == "cec.tx":
        return (args.get("timeout_ms") or 1000) / 1000 + 2
    if op in ("cec.claim", "cec.release"):
        return 6
    if op == "ir.learn":
        return (args.get("timeout_ms") or 5000) / 1000
    if op == "ir.tx":
        return 1.5 + (args.get("repeat") or 0) * 0.11
    if op == "usb.rebind":
        return 8
    if op == "wol.tx":
        return (args.get("count") or 3) * (args.get("interval_ms") or 100) / 1000
    return 0.5


class SocketExecutorClient:
    """Executor client over the Unix socket. Connects lazily, reconnects on the next call."""

    def __init__(self, path: str = "/run/rtv/executor.sock", *, connect_timeout: float = 2.0,
                 reply_slack_s: float = 2.0) -> None:
        self.path = path
        self.connect_timeout = connect_timeout
        self.reply_slack_s = reply_slack_s
        self._reader: asyncio.StreamReader | None = None
        self._writer: asyncio.StreamWriter | None = None
        self._rx_task: asyncio.Task | None = None
        self._pending: dict[str, asyncio.Future] = {}
        self._seq = 0
        self._ids = itertools.count(1)
        self._prefix = os.urandom(4).hex()
        self._lock = asyncio.Lock()          # connect + write serialisation
        self._hello: dict[str, Any] | None = None
        self._handlers: list[EventHandler] = []
        self._want_subs: list[str] = []      # ops to re-issue on reconnect

    # ---------- public API
    @property
    def connected(self) -> bool:
        return self._writer is not None and not self._writer.is_closing()

    def on_event(self, handler: EventHandler) -> None:
        """Register a callback (ev, d, sub); may be sync or async."""
        self._handlers.append(handler)

    async def connect(self) -> bool:
        async with self._lock:
            return await self._ensure()

    async def close(self) -> None:
        async with self._lock:
            await self._teardown("closed")

    async def capabilities(self) -> dict[str, Any]:
        """Executor caps (`kbd`, `mouse`, `consumer`, `cec`, `ir_tx`, ...); all False if unreachable."""
        async with self._lock:
            ok = await self._ensure()
        if not ok or not self._hello:
            return dict(NO_CAPS)
        return dict(self._hello.get("caps") or NO_CAPS)

    async def hello_info(self) -> dict[str, Any] | None:
        async with self._lock:
            await self._ensure()
        return self._hello

    async def subscribe(self, kind: str) -> dict[str, Any]:
        """kind: "cec" or "status". Re-subscribed automatically after reconnect."""
        op = f"{kind}.subscribe"
        res = await self.call(op, {})
        if res.get("ok") and op not in self._want_subs:
            self._want_subs.append(op)
        return res

    async def call(self, op: str, args: dict[str, Any], *, ttl_ms: int = 1500) -> dict[str, Any]:
        async with self._lock:
            if not await self._ensure():
                return _fail("E_CONN", f"executor unreachable at {self.path}", "not_delivered")
            res = await self._send_req(op, args, ttl_ms)
        if isinstance(res, dict):       # failed before the frame was written
            return res
        fut = res
        wait = ttl_ms / 1000 + _expected_exec_s(op, args) + self.reply_slack_s
        try:
            frame = await asyncio.wait_for(fut, wait)
        except asyncio.TimeoutError:
            return _fail("E_TIMEOUT", f"no reply to {op} within {wait:.1f}s", "ambiguous")
        except ConnectionError as e:
            return _fail("E_CONN", f"connection lost: {e}", "ambiguous")
        return self._result(frame)

    # ---------- internals
    @staticmethod
    def _result(frame: dict[str, Any]) -> dict[str, Any]:
        out: dict[str, Any] = {"ok": bool(frame.get("ok")), "rx_us": frame.get("rx_us"),
                               "done_us": frame.get("done_us"), "r": frame.get("r") or {}}
        if out["ok"]:
            out["delivery"] = "done"
        else:
            out["err"] = frame.get("err") or "E_INTERNAL"
            out["msg"] = frame.get("msg", "")
            out["delivery"] = delivery_of(out["err"])
        return out

    async def _send_req(self, op: str, args: dict[str, Any], ttl_ms: int):
        rid = f"{self._prefix}-{next(self._ids)}"
        self._seq += 1
        frame = {"k": "req", "id": rid, "seq": self._seq, "op": op, "ttl_ms": int(ttl_ms), "a": args}
        try:
            body = json.dumps(frame, separators=(",", ":")).encode()
        except (TypeError, ValueError) as e:
            return _fail("E_BAD_ARG", f"args not JSON: {e}", "not_delivered")
        if len(body) > MAX_FRAME:
            return _fail("E_BAD_ARG", "frame above 16 KiB", "not_delivered")
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending[rid] = fut
        assert self._writer
        try:
            self._writer.write(struct.pack(">I", len(body)) + body)
            await self._writer.drain()
        except (ConnectionError, OSError) as e:
            self._pending.pop(rid, None)
            await self._teardown(str(e))
            return _fail("E_CONN", f"write failed: {e}", "ambiguous")
        return fut

    async def _ensure(self) -> bool:
        if self.connected and self._hello is not None:
            return True
        await self._teardown("reconnect")
        try:
            self._reader, self._writer = await asyncio.wait_for(
                asyncio.open_unix_connection(self.path), self.connect_timeout)
        except (OSError, asyncio.TimeoutError) as e:
            log.debug("executor connect failed: %s", e)
            self._reader = self._writer = None
            return False
        self._seq = 0
        self._rx_task = asyncio.create_task(self._rx_loop(self._reader))
        fut = await self._send_req("hello", {"proto": PROTO_VERSIONS, "nonce": os.urandom(8).hex()}, 5000)
        if isinstance(fut, dict):
            return False
        try:
            frame = await asyncio.wait_for(fut, self.connect_timeout + 1)
        except (asyncio.TimeoutError, ConnectionError):
            await self._teardown("hello failed")
            return False
        if not frame.get("ok"):
            log.warning("executor refused hello: %s %s", frame.get("err"), frame.get("msg"))
            await self._teardown("hello refused")
            return False
        self._hello = frame.get("r") or {}
        for op in self._want_subs:
            await self._send_req(op, {}, 5000)   # replies resolve futures nobody awaits; fine
        return True

    async def _teardown(self, why: str) -> None:
        self._hello = None
        if self._rx_task and self._rx_task is not asyncio.current_task():
            self._rx_task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._rx_task
        self._rx_task = None
        if self._writer:
            with contextlib.suppress(Exception):
                self._writer.close()
        self._reader = self._writer = None
        self._fail_pending(why)

    def _fail_pending(self, why: str) -> None:
        for fut in self._pending.values():
            if not fut.done():
                fut.set_exception(ConnectionError(why))
        self._pending.clear()

    async def _rx_loop(self, reader: asyncio.StreamReader) -> None:
        try:
            while True:
                hdr = await reader.readexactly(4)
                (n,) = struct.unpack(">I", hdr)
                if n == 0 or n > MAX_FRAME:
                    raise ConnectionError(f"bad frame length {n}")
                frame = json.loads((await reader.readexactly(n)).decode())
                k = frame.get("k")
                if k == "res":
                    fut = self._pending.pop(frame.get("id"), None)
                    if fut and not fut.done():
                        fut.set_result(frame)
                elif k == "evt":
                    await self._dispatch(frame)
        except asyncio.CancelledError:
            raise
        except (asyncio.IncompleteReadError, ConnectionError, OSError, ValueError) as e:
            log.info("executor connection closed: %s", e)
        finally:
            if self._writer:
                with contextlib.suppress(Exception):
                    self._writer.close()
            self._writer = None
            self._hello = None
            self._fail_pending("connection lost")

    async def _dispatch(self, frame: dict[str, Any]) -> None:
        for h in list(self._handlers):
            try:
                r = h(frame.get("ev", ""), frame.get("d") or {}, frame.get("sub", 0))
                if asyncio.iscoroutine(r):
                    await r
            except Exception:
                log.exception("executor event handler failed")


class NullExecutorClient:
    """For arm B (software hub, no executor): every op is E_UNSUPPORTED, not delivered."""

    async def call(self, op: str, args: dict[str, Any], *, ttl_ms: int = 1500) -> dict[str, Any]:
        return _fail("E_UNSUPPORTED", "no executor configured", "not_delivered")

    async def capabilities(self) -> dict[str, Any]:
        return dict(NO_CAPS)

    def on_event(self, handler: EventHandler) -> None:
        pass

    async def subscribe(self, kind: str) -> dict[str, Any]:
        return await self.call(f"{kind}.subscribe", {})

    async def connect(self) -> bool:
        return False

    async def close(self) -> None:
        pass
