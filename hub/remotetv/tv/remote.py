"""Samsung WebSocket remote channel and connection manager (plan 6.2, 8.1).

States: idle -> connecting -> awaiting_allow -> connected -> degraded -> (reconnect) ...
        terminal-ish: denied (Deny / prompt timeout), unauthorized (stored token refused),
        unreachable (refused / timed out), cert_mismatch (pin_policy=enforce only).
"""
from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
from enum import Enum
from typing import Any, Awaitable, Callable

import aiohttp

from .config import SamsungConfig
from .http import NET_ERRORS, TVUnreachable
from .tokens import TokenStore

log = logging.getLogger("remotetv.tv.remote")

Listener = Callable[[str, dict[str, Any]], Any]


class ConnState(str, Enum):
    IDLE = "idle"
    CONNECTING = "connecting"
    AWAITING_ALLOW = "awaiting_allow"
    CONNECTED = "connected"
    DEGRADED = "degraded"
    DENIED = "denied"
    UNAUTHORIZED = "unauthorized"
    UNREACHABLE = "unreachable"
    CERT_MISMATCH = "cert_mismatch"
    CLOSED = "closed"


# ms.remote.imeDone this soon after our SendInputString means the TV took the text and closed the field.
TEXT_COMMIT_WINDOW_S = 2.0
# Detail of the PairingError raised when the TV said nothing for allow_timeout_s.
ALLOW_TIMED_OUT = "allow prompt timed out"
# Reconnects give up after this many silent sockets in a row with a stored token (each takes
# allow_timeout_s; a cold-booting TU7000 was silent for under 35 s).
SILENT_CONNECT_LIMIT = 4


class PairingError(Exception):
    def __init__(self, state: ConnState, detail: str = "") -> None:
        super().__init__(f"{state.value}: {detail}")
        self.state = state
        self.detail = detail


class NotConnected(Exception):
    pass


class RemoteChannel:
    def __init__(self, cfg: SamsungConfig, tokens: TokenStore,
                 session: Callable[[], aiohttp.ClientSession],
                 emit: Listener, probe: Callable[[], Awaitable[bool]]) -> None:
        self.cfg = cfg
        self.tokens = tokens
        self._session = session
        self._emit = emit
        self._probe = probe           # REST reachability check used while the TV sleeps
        self.state = ConnState.IDLE
        self.ime_open = False
        self.ime_session = 0                     # +1 per ms.remote.imeStart (a new TV keyboard)
        self.text_sent_at: float | None = None   # loop time of our last SendInputString
        self.cert_changed = False
        self.last_rx: float | None = None
        self._ws: aiohttp.ClientWebSocketResponse | None = None
        self._reader: asyncio.Task | None = None
        self._reconnector: asyncio.Task | None = None
        self._lock = asyncio.Lock()
        self._closing = False
        self._waiters: dict[str, list[asyncio.Future]] = {}

    # --------------------------------------------------------------- helpers
    @property
    def connected(self) -> bool:
        return self.state == ConnState.CONNECTED and self._ws is not None and not self._ws.closed

    def has_credentials(self) -> bool:
        return (not self.cfg.use_tls) or bool(self.tokens.token(self.cfg.tv_id))

    def _set_state(self, st: ConnState, detail: str = "") -> None:
        if st != self.state:
            log.info("tv conn %s -> %s %s", self.state.value, st.value, detail)
            self.state = st
            self._emit("conn_state", {"state": st.value, "detail": detail})

    def _url(self) -> str:
        name = base64.b64encode(self.cfg.name.encode()).decode()
        scheme = "wss" if self.cfg.use_tls else "ws"
        url = (f"{scheme}://{self.cfg.host}:{self.cfg.ws_port}"
               f"/api/v2/channels/samsung.remote.control?name={name}")
        tok = self.tokens.token(self.cfg.tv_id) if self.cfg.use_tls else None
        if tok:
            url += f"&token={tok}"
        return url

    def _ssl(self, bypass_pin: bool) -> Any:
        if not self.cfg.use_tls:
            return True  # unused for ws://
        pin = self.tokens.get(self.cfg.tv_id).get("cert_sha256")
        if pin and not bypass_pin:
            return aiohttp.Fingerprint(bytes.fromhex(pin))
        return False  # TV cert is self-signed; we pin instead of validating (6.2)

    # --------------------------------------------------------------- connect
    async def connect(self) -> None:
        """Open the remote channel; pairs (Allow prompt) if there is no valid token.
        Raises TVUnreachable or PairingError."""
        async with self._lock:
            if self.connected:
                return
            self._closing = False
            await self._connect_locked()

    async def _open_ws(self) -> aiohttp.ClientWebSocketResponse:
        bypass = self.cert_changed and self.cfg.pin_policy == "warn"
        kw: dict[str, Any] = dict(heartbeat=self.cfg.keepalive_s or None, max_msg_size=0,
                                  autoping=True)
        url = self._url()
        try:
            return await asyncio.wait_for(
                self._session().ws_connect(url, ssl=self._ssl(bypass), **kw),
                self.cfg.connect_timeout_s)
        except aiohttp.ServerFingerprintMismatch as e:
            self.cert_changed = True
            self._emit("cert_changed", {"expected": e.expected.hex(), "got": e.got.hex()})
            log.warning("TV certificate changed (pinned %s, got %s)", e.expected.hex(),
                        e.got.hex())
            if self.cfg.pin_policy == "enforce":
                self._set_state(ConnState.CERT_MISMATCH)
                raise PairingError(ConnState.CERT_MISMATCH, "certificate changed") from e
            return await asyncio.wait_for(
                self._session().ws_connect(url, ssl=self._ssl(True), **kw),
                self.cfg.connect_timeout_s)

    async def _connect_locked(self) -> None:
        self._set_state(ConnState.CONNECTING)
        had_token = bool(self.tokens.token(self.cfg.tv_id)) and self.cfg.use_tls
        try:
            ws = await self._open_ws()
        except PairingError:
            raise
        except NET_ERRORS as e:
            self._set_state(ConnState.UNREACHABLE, str(e))
            raise TVUnreachable(f"ws connect: {type(e).__name__}: {e}") from e

        loop = asyncio.get_running_loop()
        deadline = loop.time() + self.cfg.allow_timeout_s
        prompted = False
        try:
            while True:
                now = loop.time()
                if now >= deadline:
                    self._set_state(ConnState.DENIED, ALLOW_TIMED_OUT)
                    raise PairingError(ConnState.DENIED, ALLOW_TIMED_OUT)
                wait = deadline - now if prompted else min(self.cfg.prompt_detect_s, deadline - now)
                try:
                    msg = await ws.receive(timeout=wait)
                except asyncio.TimeoutError:
                    if not prompted:
                        prompted = True
                        self._set_state(ConnState.AWAITING_ALLOW, "press Allow on the TV")
                    continue
                if msg.type != aiohttp.WSMsgType.TEXT:
                    if prompted:
                        self._set_state(ConnState.DENIED, "closed during prompt")
                        raise PairingError(ConnState.DENIED, "TV closed the connection")
                    self._set_state(ConnState.UNREACHABLE, f"closed: {msg.type}")
                    raise TVUnreachable("TV closed the connection before connect")
                try:
                    data = json.loads(msg.data)
                except ValueError:
                    continue
                event = data.get("event")
                if event == "ms.channel.connect":
                    token = (data.get("data") or {}).get("token")
                    rec: dict[str, Any] = {"client_name": self.cfg.name}
                    if token:
                        rec["token"] = str(token)
                    rec.update(self._learn_cert(ws))
                    self.tokens.update(self.cfg.tv_id, **rec)
                    break
                if event in ("ms.channel.unauthorized", "ms.channel.timeOut"):
                    if had_token and not prompted and event == "ms.channel.unauthorized":
                        self.tokens.update(self.cfg.tv_id, token=None)
                        self._set_state(ConnState.UNAUTHORIZED, "stored token refused")
                        raise PairingError(ConnState.UNAUTHORIZED, "stored token refused")
                    self._set_state(ConnState.DENIED, event)
                    raise PairingError(ConnState.DENIED, event)
                self._dispatch(data)
        except BaseException:
            await ws.close()
            raise
        self._ws = ws
        self.last_rx = loop.time()
        self._set_state(ConnState.CONNECTED)
        self._reader = loop.create_task(self._read_loop(ws))

    def _learn_cert(self, ws: aiohttp.ClientWebSocketResponse) -> dict[str, Any]:
        if not self.cfg.use_tls:
            return {}
        try:
            sslobj = ws.get_extra_info("ssl_object")
            der = sslobj.getpeercert(binary_form=True) if sslobj else None
        except Exception:  # noqa: BLE001
            der = None
        if not der:
            return {}
        fp = hashlib.sha256(der).hexdigest()
        pinned = self.tokens.get(self.cfg.tv_id).get("cert_sha256")
        if pinned and pinned != fp:
            # only reachable under pin_policy=warn: keep the old pin, and keep the warning
            # raised until the owner calls accept_new_cert()
            return {}
        self.cert_changed = False
        return {"cert_sha256": fp}

    def accept_new_cert(self) -> None:
        """Owner confirmed a changed TV certificate (e.g. after a firmware update)."""
        self.tokens.update(self.cfg.tv_id, cert_sha256=None)
        self.cert_changed = False

    # ------------------------------------------------------------------ read
    async def _read_loop(self, ws: aiohttp.ClientWebSocketResponse) -> None:
        loop = asyncio.get_running_loop()
        try:
            async for msg in ws:
                if msg.type == aiohttp.WSMsgType.TEXT:
                    self.last_rx = loop.time()
                    try:
                        data = json.loads(msg.data)
                    except ValueError:
                        continue
                    self._dispatch(data)
                elif msg.type in (aiohttp.WSMsgType.ERROR, aiohttp.WSMsgType.CLOSE):
                    break
        except asyncio.CancelledError:
            raise
        except Exception as e:  # noqa: BLE001
            log.warning("ws reader error: %s", e)
        if self._ws is ws:
            self._ws = None
            self.ime_open = False
            if not self._closing:
                self._set_state(ConnState.DEGRADED, "connection dropped")
                self._start_reconnect()

    def _dispatch(self, data: dict[str, Any]) -> None:
        event = data.get("event") or ""
        if event == "ms.remote.imeStart":
            self.ime_open = True
            self.ime_session += 1
            self.text_sent_at = None
        elif event == "ms.remote.imeEnd":
            self.ime_open = False
        elif event == "ms.remote.imeDone":
            # 2020 TU7000: typed text is committed at once and the field closes, with imeDone and
            # no imeEnd. imeDone also comes when a keyboard opens, so only one soon after our text counts.
            sent = self.text_sent_at
            if sent is not None and asyncio.get_running_loop().time() - sent <= TEXT_COMMIT_WINDOW_S:
                self.ime_open = False
                self.text_sent_at = None
        for fut in self._waiters.pop(event, []):
            if not fut.done():
                fut.set_result(data)
        self._emit(event, data)

    async def wait_event(self, event: str, timeout: float) -> dict[str, Any] | None:
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self._waiters.setdefault(event, []).append(fut)
        try:
            return await asyncio.wait_for(fut, timeout)
        except asyncio.TimeoutError:
            return None
        finally:
            lst = self._waiters.get(event)
            if lst and fut in lst:
                lst.remove(fut)

    # ------------------------------------------------------------- reconnect
    def _start_reconnect(self) -> None:
        if not self.cfg.auto_reconnect or self._closing or not self.has_credentials():
            return
        if self._reconnector and not self._reconnector.done():
            return
        self._reconnector = asyncio.get_running_loop().create_task(self._reconnect_loop())

    async def _reconnect_loop(self) -> None:
        silent = 0

        def keep_trying(e: PairingError) -> bool:
            # A TV that is still booting (2020 TU7000 after a cold boot) opens the socket and says
            # nothing, which looks like an Allow prompt that timed out. With a stored token that is
            # not a refusal: try again, a few times (a real prompt would come back each time).
            nonlocal silent
            if e.state is ConnState.DENIED and e.detail == ALLOW_TIMED_OUT and self.has_credentials():
                silent += 1
                return silent < SILENT_CONNECT_LIMIT
            return False

        for delay in self.cfg.reconnect_backoff_s:
            await asyncio.sleep(delay)
            if self._closing or self.connected:
                return
            try:
                await self.connect()
                return
            except PairingError as e:
                if not keep_trying(e):
                    return
            except TVUnreachable:
                continue
        self._set_state(ConnState.UNREACHABLE, "asleep or off network")
        while not self._closing and self.cfg.auto_reconnect:
            await asyncio.sleep(self.cfg.sleep_poll_s)
            if self.connected:
                return
            if await self._probe():
                try:
                    await self.connect()
                    return
                except PairingError as e:
                    if not keep_trying(e):
                        return
                except TVUnreachable:
                    continue

    # ------------------------------------------------------------------ send
    async def send(self, msg: dict[str, Any]) -> None:
        """Raises NotConnected if nothing could have reached the TV."""
        ws = self._ws
        if ws is None or ws.closed or self.state != ConnState.CONNECTED:
            raise NotConnected(self.state.value)
        try:
            await ws.send_str(json.dumps(msg))
        except (ConnectionError, aiohttp.ClientError, RuntimeError) as e:
            # aiohttp raises before writing when the transport is closing: nothing was sent
            raise NotConnected(f"write failed: {e}") from e

    async def close(self) -> None:
        self._closing = True
        for t in (self._reconnector, self._reader):
            if t and not t.done():
                t.cancel()
                try:
                    await t
                except (asyncio.CancelledError, Exception):  # noqa: BLE001
                    pass
        ws, self._ws = self._ws, None
        if ws is not None and not ws.closed:
            await ws.close()
        self._set_state(ConnState.CLOSED)

    async def drop_for_test(self) -> None:
        """Close the socket as if the network dropped (tests)."""
        if self._ws is not None:
            await self._ws.close()
