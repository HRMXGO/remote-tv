"""Samsung Tizen TV simulator (fake WSS remote, REST, UPnP RenderingControl, WoL).

Wire shapes follow plan 8.1 (taken from the `samsungtvws` source). The simulator is a
test double, not a reference: what a real set accepts is settled by spike S1.

Ports (relative to --port-base B):
  B+0    control API (JSON, plain HTTP): /_sim/state, /_sim/log, /_sim/power, ...
  B+1    REST   (like :8001)  GET /api/v2/, /api/v2/applications/<id>; legacy ws:// remote
  B+2    WSS    (like :8002)  /api/v2/channels/samsung.remote.control?name=..&token=..
  B+197  UPnP   (like :9197)  /dmr description, RenderingControl SOAP
  B+9    UDP Wake-on-LAN listener (magic packet with the sim's MAC)

When the TV is in standby the REST, WSS and UPnP listeners are closed (connection
refused), optionally after a REST "linger" period, like a real set whose IP server
keeps answering for about a minute after power-off.
"""
from __future__ import annotations

import asyncio
import base64
import json
import logging
import os
import random
import shutil
import ssl
import subprocess
import tempfile
import time
import uuid
from dataclasses import dataclass, field
from typing import Any

from aiohttp import WSMsgType, web

log = logging.getLogger("sim")

# Candidate app ids from community lists (unverified on the owner's TV).
DEFAULT_APPS: list[tuple[str, str]] = [
    ("111299001912", "YouTube"),
    ("3201907018807", "Netflix"),
    ("3201910019365", "Prime Video"),
    ("3201901017640", "Disney+"),
    ("3201807016597", "Apple TV"),
    ("3201606009684", "Spotify"),
    ("3201601007625", "Hulu"),
    ("3201512006963", "Plex"),
    ("3201707014489", "YouTube TV"),
    ("org.tizen.browser", "Internet"),
]

KIND = web.AppKey("kind", str)

SIM_MAC_WIFI = "02:00:5E:10:00:01"
SIM_MAC_WIRED = "02:00:5E:10:00:02"


@dataclass
class SimOptions:
    port_base: int = 18000
    host: str = "127.0.0.1"
    pairing: str = "auto"          # auto | manual | deny | timeout
    allow_delay: float = 0.3       # seconds before "auto" accepts
    wake_delay: float = 2.0        # WoL -> on
    rest_linger: float = 0.0       # REST keeps answering this long after power-off
    # 2020 TU7000 "network standby" (2026-12-05): for ~2 min after power-off REST answers
    # (PowerState "standby") and the WSS remote still accepts clients; KEY_POWER then turns it on.
    net_standby: float = 0.0
    wol_ignored: bool = False      # magic packets are logged but ignored ('Power On with Mobile' off)
    start_power: str = "on"        # on | standby
    tls: bool = True
    upnp: bool = True
    installed_app_list: bool = True   # answer ed.installedApp.get (newer sets may not)
    ignore_keys: tuple[str, ...] = ()  # acked but ignored (fault injection)
    key_latency: float = 0.0       # delay before a key takes effect
    silent_connects: int = 0       # next N remote sockets open but get no answer (TV still booting)
    # 2020 TU7000 text entry (2026-12-05): text lands only after a custom.remote.textReceived
    # broadcast in the same keyboard session, and the TV then commits it and closes the field
    # (ms.remote.imeDone, no imeEnd).
    text_needs_broadcast: bool = False
    commit_on_text: bool = False
    model: str = "QN65Q80BAFXZA"
    name: str = "[TV] Samsung Q80B (sim)"


@dataclass
class AppState:
    app_id: str
    name: str
    running: bool = False
    visible: bool = False


@dataclass
class TVSimState:
    power: str = "on"
    volume: int = 12
    muted: bool = False
    source: str = "TV"
    foreground: str | None = None
    ime_open: bool = False
    text_field: str = ""
    text_ready: bool = False       # textReceived broadcast seen in this keyboard session
    submitted: list[str] = field(default_factory=list)
    pointer: list[int] = field(default_factory=lambda: [0, 0])
    tokens: dict[str, str] = field(default_factory=dict)  # token -> client name
    apps: dict[str, AppState] = field(default_factory=dict)
    off_at: float | None = None


class SamsungSim:
    """In-process simulator. `await sim.start()` / `await sim.stop()`."""

    def __init__(self, opts: SimOptions | None = None) -> None:
        self.opts = opts or SimOptions()
        self.state = TVSimState(power=self.opts.start_power)
        for app_id, name in DEFAULT_APPS:
            self.state.apps[app_id] = AppState(app_id, name)
        self.log: list[dict[str, Any]] = []
        self._seq = 0
        self._clients: set[web.WebSocketResponse] = set()
        self._pending_prompts: list[asyncio.Future] = []
        self._runners: dict[str, web.AppRunner] = {}
        self._sites: dict[str, web.TCPSite | None] = {}
        self._udp: asyncio.DatagramTransport | None = None
        self._ssl_ctx: ssl.SSLContext | None = None
        self._certdir: str | None = None
        self._tasks: set[asyncio.Task] = set()
        self.cert_der_sha256: str | None = None

    # ------------------------------------------------------------------ ports
    @property
    def ports(self) -> dict[str, int]:
        b = self.opts.port_base
        return {"control": b, "rest": b + 1, "ws": b + 2, "wol": b + 9, "upnp": b + 197}

    # ---------------------------------------------------------------- logging
    def _record(self, channel: str, kind: str, **kw: Any) -> dict[str, Any]:
        self._seq += 1
        entry = {"seq": self._seq, "t": round(time.time(), 3), "channel": channel, "kind": kind,
                 "power": self.state.power, **kw}
        self.log.append(entry)
        if len(self.log) > 5000:
            del self.log[:1000]
        log.info("%s %s %s", channel, kind, {k: v for k, v in kw.items()})
        return entry

    # ------------------------------------------------------------- lifecycle
    async def start(self) -> None:
        if self.opts.tls:
            self._ssl_ctx = self._make_ssl()
        self._runners["control"] = await self._runner(self._control_app())
        self._runners["rest"] = await self._runner(self._rest_app())
        self._runners["ws"] = await self._runner(self._ws_app())
        self._runners["upnp"] = await self._runner(self._upnp_app())
        await self._start_site("control")
        if self.state.power == "on":
            await self._net_up()
        loop = asyncio.get_running_loop()
        self._udp, _ = await loop.create_datagram_endpoint(
            lambda: _WolProtocol(self), local_addr=(self.opts.host, self.ports["wol"]))

    async def stop(self) -> None:
        for t in list(self._tasks):
            t.cancel()
        for ws in list(self._clients):
            await ws.close()
        if self._udp:
            self._udp.close()
        for r in self._runners.values():
            await r.cleanup()
        if self._certdir:
            shutil.rmtree(self._certdir, ignore_errors=True)

    async def _runner(self, app: web.Application) -> web.AppRunner:
        r = web.AppRunner(app, access_log=None, shutdown_timeout=0.5)
        await r.setup()
        return r

    async def _start_site(self, name: str) -> None:
        if self._sites.get(name):
            return
        ctx = self._ssl_ctx if name == "ws" else None
        site = web.TCPSite(self._runners[name], self.opts.host, self.ports[name],
                           ssl_context=ctx, reuse_address=True)
        await site.start()
        self._sites[name] = site

    async def _stop_site(self, name: str) -> None:
        site = self._sites.get(name)
        if site:
            self._sites[name] = None
            await site.stop()

    async def _net_up(self) -> None:
        await self._start_site("rest")
        await self._start_site("ws")
        if self.opts.upnp:
            await self._start_site("upnp")

    async def _net_down(self) -> None:
        for ws in list(self._clients):
            await ws.close()
        self._clients.clear()
        await self._stop_site("ws")
        await self._stop_site("upnp")
        if self.opts.rest_linger > 0:
            self._spawn(self._linger_then_stop_rest())
        else:
            await self._stop_site("rest")

    def _in_net_standby(self) -> bool:
        return self.state.power != "on" and self.state.off_at is not None and \
            time.time() - self.state.off_at < self.opts.net_standby

    async def _net_standby_then_down(self, off_at: float) -> None:
        await asyncio.sleep(self.opts.net_standby)
        if self.state.power != "on" and self.state.off_at == off_at:   # deep standby now
            self._record("sim", "deep_standby")
            await self._net_down_now()

    async def _net_down_now(self) -> None:
        for ws in list(self._clients):
            await ws.close()
        self._clients.clear()
        await self._stop_site("ws")
        await self._stop_site("upnp")
        await self._stop_site("rest")

    async def _linger_then_stop_rest(self) -> None:
        await asyncio.sleep(self.opts.rest_linger)
        if self.state.power != "on":
            await self._stop_site("rest")

    def _spawn(self, coro) -> asyncio.Task:
        t = asyncio.get_running_loop().create_task(coro)
        self._tasks.add(t)
        t.add_done_callback(self._tasks.discard)
        return t

    def _make_ssl(self) -> ssl.SSLContext:
        self._certdir = tempfile.mkdtemp(prefix="samsung-sim-")
        cert = os.path.join(self._certdir, "cert.pem")
        key = os.path.join(self._certdir, "key.pem")
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key,
             "-out", cert, "-days", "3650", "-subj", "/CN=SmartViewSDK-sim"],
            check=True, capture_output=True)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(cert, key)
        import hashlib
        with open(cert) as f:
            der = ssl.PEM_cert_to_DER_cert(f.read())
        self.cert_der_sha256 = hashlib.sha256(der).hexdigest()
        return ctx

    # ------------------------------------------------------------ power model
    async def set_power(self, power: str, *, reason: str = "") -> None:
        if power not in ("on", "standby"):
            raise ValueError(power)
        if power == self.state.power:
            return
        self.state.power = power
        self._record("sim", "power", value=power, reason=reason)
        if power == "on":
            self.state.off_at = None
            self.state.foreground = None
            await self._net_up()
        elif self.opts.net_standby > 0:
            self.state.off_at = time.time()
            self.state.ime_open = False
            for a in self.state.apps.values():
                a.running = a.visible = False
            self.state.foreground = None
            # The set drops its remote clients but accepts new ones (the hub reconnected at 13:56).
            for ws in list(self._clients):
                await ws.close()
            self._clients.clear()
            await self._stop_site("upnp")
            self._spawn(self._net_standby_then_down(self.state.off_at))
        else:
            self.state.off_at = time.time()
            self.state.ime_open = False
            for a in self.state.apps.values():
                a.running = a.visible = False
            self.state.foreground = None
            await self._net_down()

    def wol_packet(self, data: bytes, addr: Any) -> None:
        macs = {bytes.fromhex(m.replace(":", "")) for m in (SIM_MAC_WIFI, SIM_MAC_WIRED)}
        ok = len(data) >= 102 and data[:6] == b"\xff" * 6 and \
            any(data[6:102] == m * 16 for m in macs)
        self._record("wol", "magic_packet", valid=ok, src=str(addr[0]) if addr else None,
                     ignored=self.opts.wol_ignored)
        if ok and self.state.power != "on" and not self.opts.wol_ignored:
            self._spawn(self._wake_later())

    async def _wake_later(self, reason: str = "wol") -> None:
        await asyncio.sleep(self.opts.wake_delay)
        await self.set_power("on", reason=reason)

    def _down(self, request: web.Request) -> bool:
        """True if this listener should behave as unreachable right now."""
        if self.state.power == "on":
            return False
        if request.app[KIND] in ("rest", "ws") and self._in_net_standby():
            return False
        if request.app[KIND] == "rest" and self.state.off_at is not None and \
                time.time() - self.state.off_at < self.opts.rest_linger:
            return False
        return True

    @staticmethod
    def _drop(request: web.Request) -> web.Response:
        if request.transport:
            request.transport.close()
        return web.Response(status=503)

    # --------------------------------------------------------------- control
    def _control_app(self) -> web.Application:
        app = web.Application()
        app[KIND] = "control"
        r = app.router
        r.add_get("/_sim/state", self._c_state)
        r.add_get("/_sim/log", self._c_log)
        r.add_post("/_sim/log/clear", self._c_log_clear)
        r.add_post("/_sim/power", self._c_power)
        r.add_post("/_sim/pairing", self._c_pairing)
        r.add_post("/_sim/allow", self._c_allow)
        r.add_post("/_sim/deny", self._c_deny)
        r.add_post("/_sim/tokens/clear", self._c_tokens_clear)
        r.add_post("/_sim/ime", self._c_ime)
        r.add_post("/_sim/faults", self._c_faults)
        r.add_post("/_sim/volume", self._c_volume)
        r.add_post("/_sim/usb", self._c_usb)
        return app

    def snapshot(self) -> dict[str, Any]:
        s = self.state
        return {
            "power": s.power, "volume": s.volume, "muted": s.muted, "source": s.source,
            "foreground": s.foreground, "ime_open": s.ime_open, "text_field": s.text_field,
            "submitted": s.submitted, "pointer": s.pointer, "clients": len(self._clients),
            "paired_clients": sorted(set(s.tokens.values())),
            "pending_prompts": len([f for f in self._pending_prompts if not f.done()]),
            "pairing": self.opts.pairing, "ports": self.ports,
            "macs": {"wifi": SIM_MAC_WIFI, "wired": SIM_MAC_WIRED},
            "cert_sha256": self.cert_der_sha256,
            "apps": [{"id": a.app_id, "name": a.name, "running": a.running, "visible": a.visible}
                     for a in s.apps.values()],
        }

    async def _c_state(self, request: web.Request) -> web.Response:
        return web.json_response(self.snapshot())

    async def _c_log(self, request: web.Request) -> web.Response:
        since = int(request.query.get("since", "0"))
        return web.json_response([e for e in self.log if e["seq"] > since])

    async def _c_log_clear(self, request: web.Request) -> web.Response:
        self.log.clear()
        return web.json_response({"ok": True})

    async def _c_power(self, request: web.Request) -> web.Response:
        body = await request.json()
        await self.set_power(body["state"], reason=str(body.get("reason") or "control"))
        return web.json_response({"ok": True, "power": self.state.power})

    async def _c_pairing(self, request: web.Request) -> web.Response:
        body = await request.json()
        mode = body.get("mode", "auto")
        if mode not in ("auto", "manual", "deny", "timeout"):
            raise web.HTTPBadRequest(text="mode")
        self.opts.pairing = mode
        return web.json_response({"ok": True, "pairing": mode})

    def _resolve_prompts(self, value: bool) -> int:
        n = 0
        for f in self._pending_prompts:
            if not f.done():
                f.set_result(value)
                n += 1
        self._pending_prompts = [f for f in self._pending_prompts if not f.done()]
        return n

    async def _c_allow(self, request: web.Request) -> web.Response:
        return web.json_response({"ok": True, "resolved": self._resolve_prompts(True)})

    async def _c_deny(self, request: web.Request) -> web.Response:
        return web.json_response({"ok": True, "resolved": self._resolve_prompts(False)})

    async def _c_tokens_clear(self, request: web.Request) -> web.Response:
        self.state.tokens.clear()
        self._record("sim", "tokens_cleared")
        return web.json_response({"ok": True})

    async def _c_ime(self, request: web.Request) -> web.Response:
        body = await request.json()
        await self.set_ime(bool(body.get("open", True)))
        return web.json_response({"ok": True, "ime_open": self.state.ime_open})

    async def _c_faults(self, request: web.Request) -> web.Response:
        body = await request.json()
        if "ignore_keys" in body:
            self.opts.ignore_keys = tuple(body["ignore_keys"])
        for k in ("key_latency", "wake_delay", "rest_linger", "allow_delay", "net_standby"):
            if k in body:
                setattr(self.opts, k, float(body[k]))
        if "installed_app_list" in body:
            self.opts.installed_app_list = bool(body["installed_app_list"])
        if "silent_connects" in body:
            self.opts.silent_connects = int(body["silent_connects"])
        for k in ("text_needs_broadcast", "commit_on_text", "wol_ignored"):
            if k in body:
                setattr(self.opts, k, bool(body[k]))
        if "upnp" in body:
            self.opts.upnp = bool(body["upnp"])
            if not self.opts.upnp:
                await self._stop_site("upnp")
            elif self.state.power == "on":
                await self._start_site("upnp")
        return web.json_response({"ok": True})

    async def _c_volume(self, request: web.Request) -> web.Response:
        body = await request.json()
        if "level" in body:
            self.state.volume = max(0, min(100, int(body["level"])))
        if "muted" in body:
            self.state.muted = bool(body["muted"])
        return web.json_response({"ok": True})

    async def _c_usb(self, request: web.Request) -> web.Response:
        """Input arriving over the hub's USB keyboard (mock executor bridge, `--mock-sim`).
        {"key": "KEY_UP"} acts like the remote key; {"char": "a"} / {"backspace": 1} edit the
        focused text field while the on-screen keyboard is open."""
        body = await request.json()
        s = self.state
        if "key" in body:
            await self._key(str(body["key"]), "Click", channel="usb")
        elif "char" in body:
            ch = str(body["char"])
            accepted = s.power == "on" and s.ime_open
            if accepted:
                s.text_field += ch
            self._record("usb", "char", char=ch, accepted=accepted, text=s.text_field)
        elif "backspace" in body:
            n = int(body.get("backspace") or 1)
            accepted = s.power == "on" and s.ime_open
            if accepted:
                s.text_field = s.text_field[:-n] if n < len(s.text_field) else ""
            self._record("usb", "backspace", n=n, accepted=accepted, text=s.text_field)
        else:
            raise web.HTTPBadRequest(text="key, char or backspace")
        return web.json_response({"ok": True, "text_field": s.text_field})

    async def set_ime(self, open_: bool) -> None:
        if open_ == self.state.ime_open:
            return
        self.state.ime_open = open_
        if open_:
            self.state.text_field = ""
            self.state.text_ready = False
        self._record("sim", "ime", open=open_)
        await self._broadcast({"event": "ms.remote.imeStart" if open_ else "ms.remote.imeEnd",
                               "data": ""})

    async def _broadcast(self, msg: dict[str, Any]) -> None:
        raw = json.dumps(msg)
        for ws in list(self._clients):
            try:
                await ws.send_str(raw)
            except Exception:  # noqa: BLE001
                self._clients.discard(ws)

    # ------------------------------------------------------------------ REST
    def _rest_app(self) -> web.Application:
        app = web.Application()
        app[KIND] = "rest"
        r = app.router
        r.add_get("/api/v2/", self._r_info)
        r.add_get("/api/v2/applications/{app_id}", self._r_app_get)
        r.add_post("/api/v2/applications/{app_id}", self._r_app_post)
        r.add_put("/api/v2/applications/{app_id}", self._r_app_post)
        r.add_delete("/api/v2/applications/{app_id}", self._r_app_delete)
        # legacy (pre-2016 style) plain ws:// remote on the REST port, no token
        r.add_get("/api/v2/channels/samsung.remote.control", self._ws_remote)
        return app

    async def _r_info(self, request: web.Request) -> web.Response:
        if self._down(request):
            return self._drop(request)
        power = "on" if self.state.power == "on" else "standby"
        return web.json_response({
            "device": {
                "FrameTVSupport": "false", "GamePadSupport": "true", "ImeSyncedSupport": "true",
                "Language": "en_US", "OS": "Tizen", "PowerState": power,
                "TokenAuthSupport": "true", "VoiceSupport": "true",
                "WallScreenRatio": "0", "WallService": "false",
                "countryCode": "US", "description": "Samsung DTV RCR",
                "developerIP": "0.0.0.0", "developerMode": "0", "duid": "uuid:sim-0001",
                "firmwareVersion": "Unknown", "id": "uuid:sim-0001", "ip": self.opts.host,
                "model": "22_PONTUSM_QTV", "modelName": self.opts.model, "name": self.opts.name,
                "networkType": "wireless", "resolution": "3840x2160", "smartHubAgreement": "true",
                "type": "Samsung SmartTV", "udn": "uuid:sim-0001", "wifiMac": SIM_MAC_WIFI,
            },
            "id": "uuid:sim-0001", "isSupport": "{\"remote_available\":\"true\"}",
            "name": self.opts.name, "remote": "1.0", "type": "Samsung SmartTV",
            "uri": f"http://{self.opts.host}:{self.ports['rest']}/api/v2/", "version": "2.0.25",
        })

    def _app_json(self, a: AppState) -> dict[str, Any]:
        return {"id": a.app_id, "name": a.name, "running": a.running, "version": "1.0.0",
                "visible": a.visible}

    async def _r_app_get(self, request: web.Request) -> web.Response:
        if self._down(request) or self.state.power != "on":
            return self._drop(request)
        a = self.state.apps.get(request.match_info["app_id"])
        if not a:
            raise web.HTTPNotFound(text=json.dumps({"code": 404, "message": "Not found"}))
        return web.json_response(self._app_json(a))

    async def _r_app_post(self, request: web.Request) -> web.Response:
        if self._down(request) or self.state.power != "on":
            return self._drop(request)
        app_id = request.match_info["app_id"]
        a = self.state.apps.get(app_id)
        self._record("rest", "launch", app_id=app_id, found=bool(a))
        if not a:
            raise web.HTTPNotFound(text=json.dumps({"code": 404, "message": "Not found"}))
        self._spawn(self._launch(a, delay=0.2))
        return web.Response(text="true", content_type="application/json")

    async def _r_app_delete(self, request: web.Request) -> web.Response:
        if self._down(request) or self.state.power != "on":
            return self._drop(request)
        a = self.state.apps.get(request.match_info["app_id"])
        if not a:
            raise web.HTTPNotFound()
        self._record("rest", "close", app_id=a.app_id)
        a.running = a.visible = False
        if self.state.foreground == a.app_id:
            self.state.foreground = None
        return web.Response(text="true", content_type="application/json")

    async def _launch(self, a: AppState, delay: float) -> None:
        await asyncio.sleep(delay)
        if self.state.power != "on":
            return
        for other in self.state.apps.values():
            other.visible = False
        a.running = a.visible = True
        self.state.foreground = a.app_id
        self.state.ime_open = False

    # --------------------------------------------------------------- WS remote
    def _ws_app(self) -> web.Application:
        app = web.Application()
        app[KIND] = "ws"
        app.router.add_get("/api/v2/channels/samsung.remote.control", self._ws_remote)
        return app

    async def _ws_remote(self, request: web.Request) -> web.StreamResponse:
        if self._down(request):
            return self._drop(request)
        legacy = request.app[KIND] == "rest"
        raw_name = request.query.get("name", "")
        try:
            name = base64.b64decode(raw_name).decode("utf-8", "replace")
        except Exception:  # noqa: BLE001
            name = raw_name
        token = request.query.get("token")
        ws = web.WebSocketResponse(autoping=True)
        await ws.prepare(request)
        self._record("ws", "client_open", client=name, has_token=bool(token), legacy=legacy)
        if self.opts.silent_connects > 0 and not legacy:
            # A 2020 TU7000 after a cold boot: the socket opens, then nothing, even for a known token.
            self.opts.silent_connects -= 1
            self._record("ws", "silent", client=name)
            async for _ in ws:
                pass
            return ws

        authorized = legacy or (token is not None and self.state.tokens.get(token) == name)
        if not authorized:
            authorized = await self._prompt(ws, name)
            if authorized is None:  # prompt timed out: TV just stops talking, then closes
                await ws.close()
                return ws
            if not authorized:
                await ws.send_str(json.dumps({"event": "ms.channel.unauthorized"}))
                await ws.close()
                return ws
            token = str(random.randint(10_000_000, 99_999_999))
            self.state.tokens[token] = name
        data: dict[str, Any] = {"clients": [{"attributes": {"name": raw_name},
                                             "connectTime": int(time.time() * 1000),
                                             "deviceName": raw_name, "id": str(uuid.uuid4()),
                                             "isHost": False}],
                                "id": str(uuid.uuid4())}
        if not legacy:
            data["token"] = token
        await ws.send_str(json.dumps({"event": "ms.channel.connect", "data": data}))
        await ws.send_str(json.dumps({"event": "ms.channel.ready", "data": {}}))
        self._clients.add(ws)
        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        await self._ws_message(ws, json.loads(msg.data))
                    except (ValueError, KeyError, TypeError) as e:
                        self._record("ws", "bad_message", error=str(e))
                        await ws.send_str(json.dumps({"event": "ms.error",
                                                      "data": {"message": str(e)}}))
                elif msg.type in (WSMsgType.ERROR, WSMsgType.CLOSE):
                    break
        finally:
            self._clients.discard(ws)
            self._record("ws", "client_close", client=name)
        return ws

    async def _prompt(self, ws: web.WebSocketResponse, name: str) -> bool | None:
        mode = self.opts.pairing
        self._record("ws", "allow_prompt", client=name, mode=mode)
        if mode == "deny":
            await asyncio.sleep(self.opts.allow_delay)
            return False
        if mode == "auto":
            await asyncio.sleep(self.opts.allow_delay)
            return True
        if mode == "timeout":
            await asyncio.sleep(30)
            return None
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending_prompts.append(fut)
        try:
            return await asyncio.wait_for(fut, 30)
        except asyncio.TimeoutError:
            return None

    async def _ws_message(self, ws: web.WebSocketResponse, msg: dict[str, Any]) -> None:
        method = msg.get("method")
        params = msg.get("params") or {}
        if method == "ms.remote.control":
            kind = params.get("TypeOfRemote")
            if kind == "SendRemoteKey":
                await self._key(params["DataOfCmd"], params.get("Cmd", "Click"))
            elif kind == "SendInputString":
                text = base64.b64decode(params["Cmd"]).decode("utf-8")
                accepted = self.state.ime_open and (self.state.text_ready or not self.opts.text_needs_broadcast)
                if accepted:
                    self.state.text_field = text   # replaces (assumption [U] in plan 6.9)
                self._record("ws", "text", text=text, accepted=accepted)
                if accepted and self.opts.commit_on_text:
                    self.state.submitted.append(text)
                    self.state.ime_open = False
                    self._record("sim", "ime", open=False, committed=True)
                    await self._broadcast({"event": "ms.remote.imeDone", "data": ""})
            elif kind == "SendInputEnd":
                self._record("ws", "text_end", text=self.state.text_field,
                             accepted=self.state.ime_open)
                if self.state.ime_open:
                    self.state.submitted.append(self.state.text_field)
                    await self.set_ime(False)
            elif kind == "ProcessMouseDevice":
                cmd = params.get("Cmd")
                pos = params.get("Position") or {}
                if cmd == "Move":
                    self.state.pointer[0] += int(pos.get("x", 0))
                    self.state.pointer[1] += int(pos.get("y", 0))
                self._record("ws", "pointer", cmd=cmd, x=pos.get("x"), y=pos.get("y"))
            else:
                self._record("ws", "unknown_remote", params=params)
        elif method == "ms.channel.emit":
            event = params.get("event")
            if event == "ed.apps.launch":
                data = params.get("data") or {}
                app_id = data.get("appId")
                a = self.state.apps.get(app_id)
                self._record("ws", "launch", app_id=app_id, found=bool(a),
                             action_type=data.get("action_type"), meta=data.get("metaTag"))
                if a:
                    self._spawn(self._launch(a, delay=0.2))
                await ws.send_str(json.dumps({"event": "ed.apps.launch",
                                              "data": 200 if a else 404, "from": "host"}))
            elif event == "ed.installedApp.get":
                self._record("ws", "installed_apps", answered=self.opts.installed_app_list)
                if self.opts.installed_app_list:
                    apps = [{"appId": a.app_id, "app_type": 2, "icon": "", "is_lock": 0,
                             "name": a.name} for a in self.state.apps.values()]
                    await ws.send_str(json.dumps({"event": "ed.installedApp.get",
                                                  "data": {"data": apps}, "from": "host"}))
            elif event == "custom.remote.textReceived":
                self.state.text_ready = self.state.ime_open
                self._record("ws", "text_received_broadcast")
            else:
                self._record("ws", "unknown_emit", event=event)
        else:
            self._record("ws", "unknown_method", method=method)

    async def _key(self, key: str, cmd: str, channel: str = "ws") -> None:
        if self.state.power != "on" and key == "KEY_POWER" and cmd != "Release" and \
                key not in self.opts.ignore_keys and self._in_net_standby():
            # Network standby: the power key turns the set back on.
            self._record(channel, "key", key=key, cmd=cmd, ignored=False, effect="on")
            self._spawn(self._wake_later(reason=key))
            return
        ignored = key in self.opts.ignore_keys or self.state.power != "on"
        entry = self._record(channel, "key", key=key, cmd=cmd, ignored=ignored)
        if ignored or cmd == "Release":
            return
        if self.opts.key_latency:
            await asyncio.sleep(self.opts.key_latency)
        s = self.state
        effect: str | None = None
        if key == "KEY_VOLUP":
            s.volume = min(100, s.volume + 1)
            s.muted = False
            effect = f"volume={s.volume}"
        elif key == "KEY_VOLDOWN":
            s.volume = max(0, s.volume - 1)
            effect = f"volume={s.volume}"
        elif key == "KEY_MUTE":
            s.muted = not s.muted
            effect = f"muted={s.muted}"
        elif key in ("KEY_POWER", "KEY_POWEROFF"):
            entry["effect"] = "standby"
            self._spawn(self.set_power("standby", reason=key))
            return
        elif key == "KEY_HOME":
            for a in s.apps.values():
                a.visible = False
            s.foreground = None
            effect = "home"
        elif key in ("KEY_RETURN", "KEY_EXIT"):
            if s.ime_open:
                await self.set_ime(False)
            effect = "back"
        elif key == "KEY_SOURCE" or key == "KEY_HDMI":
            order = ["TV", "HDMI1", "HDMI2", "HDMI3", "HDMI4"]
            s.source = order[(order.index(s.source) + 1) % len(order)] if s.source in order \
                else "HDMI1"
            s.foreground = None
            effect = f"source={s.source}"
        elif key.startswith("KEY_HDMI") and key[8:].isdigit():
            s.source = "HDMI" + key[8:]
            s.foreground = None
            effect = f"source={s.source}"
        elif key == "KEY_ENTER" and s.ime_open:
            s.submitted.append(s.text_field)
            await self.set_ime(False)
            effect = "submit"
        entry["effect"] = effect


    # ------------------------------------------------------------------ UPnP
    def _upnp_app(self) -> web.Application:
        app = web.Application()
        app[KIND] = "upnp"
        app.router.add_get("/dmr", self._u_desc)
        app.router.add_post("/upnp/control/RenderingControl1", self._u_rc)
        return app

    async def _u_desc(self, request: web.Request) -> web.Response:
        if self._down(request):
            return self._drop(request)
        return web.Response(text=_DMR_XML.replace("{name}", self.opts.name),
                            content_type="text/xml")

    async def _u_rc(self, request: web.Request) -> web.Response:
        if self._down(request):
            return self._drop(request)
        action = request.headers.get("SOAPACTION", "").strip('"').split("#")[-1]
        body = await request.text()
        s = self.state
        out = ""
        if action == "GetVolume":
            out = f"<CurrentVolume>{s.volume}</CurrentVolume>"
        elif action == "SetVolume":
            level = int(_xml_val(body, "DesiredVolume"))
            s.volume = max(0, min(100, level))
            out = ""
        elif action == "GetMute":
            out = f"<CurrentMute>{1 if s.muted else 0}</CurrentMute>"
        elif action == "SetMute":
            s.muted = _xml_val(body, "DesiredMute").strip() in ("1", "true", "True")
        else:
            self._record("upnp", "unknown_action", action=action)
            return web.Response(status=500, text=_SOAP_FAULT, content_type="text/xml")
        self._record("upnp", action, volume=s.volume, muted=s.muted)
        return web.Response(
            text=_SOAP_OK.format(action=action, out=out), content_type="text/xml",
            charset="utf-8")


def _xml_val(body: str, tag: str) -> str:
    start = body.find(f"<{tag}>")
    end = body.find(f"</{tag}>")
    if start < 0 or end < 0:
        raise KeyError(tag)
    return body[start + len(tag) + 2:end]


_SOAP_OK = ('<?xml version="1.0" encoding="utf-8"?>'
            '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
            's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>'
            '<u:{action}Response xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">'
            '{out}</u:{action}Response></s:Body></s:Envelope>')
_SOAP_FAULT = ('<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/'
               'envelope/"><s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError'
               '</faultstring><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0">'
               '<errorCode>401</errorCode><errorDescription>Invalid Action</errorDescription>'
               '</UPnPError></detail></s:Fault></s:Body></s:Envelope>')
_DMR_XML = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
 <specVersion><major>1</major><minor>0</minor></specVersion>
 <device>
  <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
  <friendlyName>{name}</friendlyName>
  <manufacturer>Samsung Electronics</manufacturer>
  <modelName>UE65Q80B</modelName>
  <UDN>uuid:sim-dmr-0001</UDN>
  <serviceList>
   <service>
    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
    <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
    <controlURL>/upnp/control/RenderingControl1</controlURL>
    <eventSubURL>/upnp/event/RenderingControl1</eventSubURL>
    <SCPDURL>/RenderingControl_1.xml</SCPDURL>
   </service>
   <service>
    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
    <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
    <controlURL>/upnp/control/AVTransport1</controlURL>
    <eventSubURL>/upnp/event/AVTransport1</eventSubURL>
    <SCPDURL>/AVTransport_1.xml</SCPDURL>
   </service>
  </serviceList>
 </device>
</root>
"""


class _WolProtocol(asyncio.DatagramProtocol):
    def __init__(self, sim: SamsungSim) -> None:
        self.sim = sim

    def datagram_received(self, data: bytes, addr: Any) -> None:
        self.sim.wol_packet(data, addr)
