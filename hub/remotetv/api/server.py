"""Hub API server (plan 8.2, 9.1, 9.3): HTTPS one-shots, WSS session, static web app."""
from __future__ import annotations

import asyncio
import ipaddress
import json
import logging
import time
from pathlib import Path
from typing import Any

from aiohttp import WSCloseCode, WSMsgType, web

from ..core.clock import hub_ms
from ..core.coordinator import ApiError
from ..core.hub import Hub
from ..core.version import __version__
from .auth import DeviceStore, PairingWindow, RateLimiter
from .tls import cert_sha256, local_ips, primary_ip

log = logging.getLogger(__name__)

HTTP_STATUS = {"E_AUTH": 401, "E_FORBIDDEN": 403, "E_PROTO_VERSION": 426, "E_BAD_REQUEST": 400,
               "E_EXPIRED": 408, "E_BUSY": 409, "E_RATE": 429, "E_UNSUPPORTED": 422, "E_NOT_FOUND": 404,
               "E_TV_UNREACHABLE": 503, "E_CHANNEL_DOWN": 503, "E_PROVIDER": 502, "E_INTERNAL": 500}
MAX_FRAME = 64 * 1024
HELLO_TIMEOUT_S = 5.0
WS_CLOSE_S = 2.0           # per session at shutdown: send GOING_AWAY, then drop the connection

HUB_KEY: web.AppKey["HubServer"] = web.AppKey("hubserver")


def err(code: str, msg: str, retryable: bool = False) -> web.Response:
    return web.json_response({"code": code, "msg": msg, "retryable": retryable}, status=HTTP_STATUS.get(code, 400))


class WsSession:
    def __init__(self, ws: web.WebSocketResponse, device_id: str, device_name: str, role: str) -> None:
        self.ws = ws
        self.device_id = device_id
        self.device_name = device_name
        self.role = role
        self._lock = asyncio.Lock()

    async def send(self, t: str, body: dict[str, Any], re: str | None = None) -> None:
        frame: dict[str, Any] = {"v": 1, "t": t}
        if re:
            frame["re"] = re
        frame["body"] = body
        if self.ws.closed:
            return
        async with self._lock:
            try:
                await self.ws.send_str(json.dumps(frame, separators=(",", ":"), default=str))
            except (ConnectionError, RuntimeError):
                pass


class HubServer:
    def __init__(self, hub: Hub, *, cert_path: Path | None = None) -> None:
        self.hub = hub
        self.cfg = hub.cfg
        self.devices = DeviceStore(self.cfg.data_dir)
        self.pairing = PairingWindow()
        self.pair_limit = RateLimiter(5, 60, lockout_s=600)
        self.pair_limit_global = RateLimiter(20, 60)
        self.auth_fail_limit = RateLimiter(30, 60)
        self.cert_path = cert_path
        self.cert_sha = cert_sha256(cert_path) if cert_path else ""
        self._ips = local_ips()
        self._ips_at = time.monotonic()
        self.web_root = self.cfg.web_root
        self._sockets: set[web.WebSocketResponse] = set()     # open sessions, closed at shutdown
        self._tasks: set[asyncio.Task[None]] = set()           # in-flight session frames

    # ---- pairing console ----------------------------------------------------------
    def open_pairing(self, announce: bool = True) -> dict[str, str]:
        secret, code = self.pairing.open()
        ip = primary_ip()
        scheme = "https" if self.cfg.tls else "http"
        port = self.cfg.port
        info = {
            "code": code, "secret": secret,
            "link": f"{scheme}://{ip}:{port}/#pair={secret}",
            "qr": f"rtv://pair?h={self.hub.identity['hub_id']}&a={ip}&p={port}&c={self.cert_sha}&s={secret}",
        }
        if announce:
            print("\n" + "=" * 64 + f"\nPAIRING OPEN for {self.pairing.remaining_s()} s\n"
                  f"  code:   {code}\n  link:   {info['link']}\n  qr:     {info['qr']}\n"
                  + (f"  cert sha256: {self.cert_sha}\n" if self.cert_sha else "") + "=" * 64 + "\n", flush=True)
        return info

    # ---- middleware -----------------------------------------------------------------
    def _host_ok(self, host: str | None) -> bool:
        if not self.cfg.host_check:
            return True
        if not host:
            return False
        h = host.strip().lower()
        if h.startswith("["):
            end = h.find("]")
            if end < 0:
                return False
            name = h[1:end]
            if "%" in name:
                return False
        else:
            name = h.rsplit(":", 1)[0] if h.count(":") == 1 else h
            if h.count(":") > 1:
                return False      # unbracketed IPv6 is refused
        name = name.rstrip(".") if name.endswith(".") and not name.endswith("..") else name
        allowed = {"localhost", f"{self.hub.identity['hub_id']}.local", *[a.lower() for a in self.cfg.allowed_hosts]}
        if name in allowed:
            return True
        try:
            ip = str(ipaddress.ip_address(name))
        except ValueError:
            return False
        if time.monotonic() - self._ips_at > 30:
            self._ips, self._ips_at = local_ips(), time.monotonic()
        return ip in self._ips or ip == "127.0.0.1"

    @web.middleware
    async def guard(self, request: web.Request, handler: Any) -> web.StreamResponse:
        if not self._host_ok(request.headers.get("Host")):
            return web.Response(status=421, text="misdirected request")
        origin = request.headers.get("Origin")
        if origin is not None:
            scheme = "https" if request.secure else "http"
            if origin.lower() != f"{scheme}://{request.headers.get('Host', '').lower()}":
                return err("E_FORBIDDEN", "cross-origin requests are refused")
        resp = await handler(request)
        resp.headers.setdefault("X-Content-Type-Options", "nosniff")
        resp.headers.setdefault("Referrer-Policy", "no-referrer")
        resp.headers.setdefault("X-Frame-Options", "DENY")
        if request.path.startswith("/v1/"):
            resp.headers.setdefault("Cache-Control", "no-store")
        return resp

    def _auth(self, request: web.Request, allow_quick: bool = False) -> tuple[Any, str]:
        h = request.headers.get("Authorization", "")
        cred = h[7:].strip() if h.lower().startswith("bearer ") else None
        res = self.devices.authenticate(cred)
        if res is None:
            peer = request.remote or "?"
            if not self.auth_fail_limit.allow(peer):
                raise ApiError("E_RATE", "too many failed attempts", True)
            raise ApiError("E_AUTH", "missing, unknown or revoked credential")
        dev, kind = res
        if kind == "quick" and not allow_quick:
            raise ApiError("E_FORBIDDEN", "the quick credential can't do this")
        return dev, kind

    # ---- HTTP handlers --------------------------------------------------------------
    async def health(self, request: web.Request) -> web.Response:
        return web.json_response({"hub_id": self.hub.identity["hub_id"], "version": __version__,
                                  "pairing_open": self.pairing.is_open, "cert_sha256": self.cert_sha})

    async def cert(self, request: web.Request) -> web.Response:
        if not self.cert_path:
            return err("E_NOT_FOUND", "TLS is off")
        return web.Response(body=self.cert_path.read_bytes(), content_type="application/x-x509-ca-cert",
                            headers={"Content-Disposition": 'attachment; filename="remotetv-hub.crt"'})

    async def pair(self, request: web.Request) -> web.Response:
        peer = request.remote or "?"

        def refuse(code: str, msg: str, retryable: bool = False) -> web.Response:
            # shown on the console: the operator is usually watching it while pairing
            print(f"Pairing refused from {peer}: {msg}", flush=True)
            return err(code, msg, retryable)

        if not self.pair_limit.allow(peer) or not self.pair_limit_global.allow("*"):
            return refuse("E_RATE", "too many pairing attempts; wait 10 minutes", True)
        try:
            body = await request.json()
        except Exception:
            return refuse("E_BAD_REQUEST", "JSON body required")
        if not isinstance(body, dict):
            return refuse("E_BAD_REQUEST", "JSON object required")
        if not self.pairing.is_open:
            return refuse("E_AUTH", "pairing is not open: type 'pair' on the hub console or restart it with --pair")
        if not self.pairing.consume(body.get("secret"), body.get("code")):
            return refuse("E_AUTH", "bad or expired pairing secret")
        name = str(body.get("device_name") or "phone")[:64]
        dev, full, quick = self.devices.add(name, "owner")
        print(f"Paired {name!r} as {dev.device_id} (owner). Pairing closed.", flush=True)
        return web.json_response({"device_id": dev.device_id, "role": dev.role, "full_credential": full,
                                  "quick_credential": quick, "hub_id": self.hub.identity["hub_id"],
                                  "tv_id": self.hub.identity["tv_id"]})

    async def state(self, request: web.Request) -> web.Response:
        try:
            _, kind = self._auth(request, allow_quick=True)
        except ApiError as e:
            return err(e.code, e.msg, e.retryable)
        return web.json_response(self.hub.state.update_body(reduced=(kind == "quick")))

    async def apps(self, request: web.Request) -> web.Response:
        try:
            self._auth(request)
        except ApiError as e:
            return err(e.code, e.msg, e.retryable)
        if not self.hub.catalog.loaded:
            await self.hub.catalog.refresh(self.hub.driver)
        return web.json_response({"apps": [{"app_id": a.app_id, "name": a.name} for a in self.hub.catalog.apps]})

    async def command(self, request: web.Request) -> web.Response:
        try:
            dev, _ = self._auth(request)
            body = await self._json(request)
            return web.json_response(await self.hub.coordinator.oneshot(dev.device_id, dev.name, body))
        except ApiError as e:
            return err(e.code, e.msg, e.retryable)

    async def quick(self, request: web.Request) -> web.Response:
        try:
            dev, _ = self._auth(request, allow_quick=True)
            body = await self._json(request)
            action = body.get("action")
            if not isinstance(action, str):
                raise ApiError("E_BAD_REQUEST", "action required")
            res = await asyncio.wait_for(self.hub.coordinator.quick(dev.device_id, action), timeout=2.0)
            return web.json_response(res)
        except asyncio.TimeoutError:
            return web.json_response({"status": "sent_unverified", "state": {}})
        except ApiError as e:
            return err(e.code, e.msg, e.retryable)

    @staticmethod
    async def _json(request: web.Request) -> dict[str, Any]:
        try:
            body = await request.json()
        except Exception:
            raise ApiError("E_BAD_REQUEST", "JSON body required")
        if not isinstance(body, dict):
            raise ApiError("E_BAD_REQUEST", "JSON object required")
        return body

    # ---- WebSocket -------------------------------------------------------------------
    async def ws(self, request: web.Request) -> web.StreamResponse:
        ws = web.WebSocketResponse(max_msg_size=MAX_FRAME, heartbeat=30.0)
        await ws.prepare(request)
        h = request.headers.get("Authorization", "")
        pre = self.devices.authenticate(h[7:].strip()) if h.lower().startswith("bearer ") else None
        if pre is not None and pre[1] != "full":
            pre = None
        session: WsSession | None = None
        coord = self.hub.coordinator

        async def send_err(code: str, msg: str, re: str | None = None) -> None:
            frame = {"v": 1, "t": "error", "body": {"code": code, "msg": msg, "retryable": False}}
            if re:
                frame["re"] = re
            await ws.send_str(json.dumps(frame))

        self._sockets.add(ws)
        try:
            while True:
                try:
                    msg = await ws.receive(timeout=None if session else HELLO_TIMEOUT_S)
                except asyncio.TimeoutError:
                    await send_err("E_AUTH", "send session.hello first")
                    break
                if msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSING, WSMsgType.CLOSED, WSMsgType.ERROR):
                    break
                if msg.type != WSMsgType.TEXT:
                    await send_err("E_BAD_REQUEST", "text frames only")
                    continue
                try:
                    frame = json.loads(msg.data)
                    if not isinstance(frame, dict):
                        raise ValueError
                except ValueError:
                    await send_err("E_BAD_REQUEST", "malformed JSON")
                    continue
                t, mid = frame.get("t"), frame.get("id")
                if session is None:
                    if t != "session.hello":
                        await send_err("E_AUTH", "send session.hello first", mid)
                        break
                    body = frame.get("body") or {}
                    res = pre
                    if res is None:
                        res = self.devices.authenticate(body.get("credential"))
                        if res is not None and res[1] != "full":
                            res = None
                    if res is None:
                        if not self.auth_fail_limit.allow(request.remote or "?"):
                            await send_err("E_RATE", "too many failed attempts", mid)
                        else:
                            await send_err("E_AUTH", "missing, unknown or revoked credential", mid)
                        break
                    proto = body.get("proto", [1])
                    if isinstance(proto, int):
                        proto = [proto]
                    if 1 not in (proto or [1]):
                        await send_err("E_PROTO_VERSION", "hub speaks protocol 1", mid)
                        break
                    dev = res[0]
                    name = str(body.get("device_name") or dev.name)[:64]
                    session = WsSession(ws, dev.device_id, name, dev.role)
                    info = self.hub.info()
                    await session.send("session.welcome", {"proto": 1, "hub_id": info["hub_id"],
                                                           "hub_version": info["hub_version"], "tv_id": info["tv_id"],
                                                           "role": dev.role, "device_id": dev.device_id,
                                                           "hub_ms": hub_ms(), "caps": self.hub.caps()}, re=mid)
                    coord.add_session(session)
                    await session.send("state.update", self.hub.state.update_body())
                    asyncio.get_running_loop().create_task(coord.prewarm())
                    continue
                if t == "session.hello":
                    continue
                task = asyncio.get_running_loop().create_task(coord.handle(session, frame))
                self._tasks.add(task)
                task.add_done_callback(self._tasks.discard)
        finally:
            self._sockets.discard(ws)
            if session is not None:
                coord.remove_session(session)
            if not ws.closed:
                await ws.close()
        return ws

    async def close_sessions(self, app: web.Application) -> None:
        """on_shutdown (Ctrl-C). aiohttp has already stopped reading every connection, so an open
        session would sit in receive() until the heartbeat gave up (~45 s) with runner.cleanup()
        waiting on it. Cancel in-flight frames and tell each phone the hub is going away."""
        for t in list(self._tasks):
            t.cancel()

        async def close(ws: web.WebSocketResponse) -> None:
            try:   # wakes the handler's receive(); bounded: a phone that stopped reading stalls the drain
                await asyncio.wait_for(ws.close(code=WSCloseCode.GOING_AWAY, message=b"hub stopping"), WS_CLOSE_S)
            except (asyncio.TimeoutError, ConnectionError):
                pass   # runner cleanup force-closes the connection next

        await asyncio.gather(*(close(ws) for ws in list(self._sockets)))
        if self._tasks:
            await asyncio.wait(list(self._tasks), timeout=WS_CLOSE_S)

    # ---- static web app ------------------------------------------------------------
    async def index(self, request: web.Request) -> web.StreamResponse:
        if self.web_root and (self.web_root / "index.html").exists():
            return web.FileResponse(self.web_root / "index.html", headers={"Cache-Control": "no-cache"})
        return web.Response(text="<!doctype html><title>Remote TV hub</title><p>Hub is running. The web app "
                                 "(web/) was not found.</p>", content_type="text/html")

    def build_app(self) -> web.Application:
        app = web.Application(middlewares=[self.guard], client_max_size=MAX_FRAME)
        app[HUB_KEY] = self
        app.on_shutdown.append(self.close_sessions)
        r = app.router
        r.add_get("/v1/health", self.health)
        r.add_get("/v1/cert.pem", self.cert)
        r.add_post("/v1/pair", self.pair)
        r.add_get("/v1/state", self.state)
        r.add_get("/v1/apps", self.apps)
        r.add_post("/v1/command", self.command)
        r.add_post("/v1/quick", self.quick)
        r.add_get("/v1/ws", self.ws)
        r.add_get("/", self.index)
        if self.web_root and self.web_root.is_dir():
            r.add_static("/", self.web_root, show_index=False, follow_symlinks=False)
        return app
