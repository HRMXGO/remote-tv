"""Mock hub for developing and testing the web app without the brain lane.

Speaks the hub API of plan 8.2 closely enough to drive every screen: pairing, session,
state updates, keys with holds, tools, keyboard, pointer, natural language with plan,
progress, confirmation prompts and results. The TV is a tiny in-memory model.

Run (from the repo root):
    hub/.venv/bin/python web/dev/mockhub.py --port 8080 [--secret ABC123]
then open http://localhost:8080/ (or http://<mac-ip>:8080/#pair=<secret> on a phone;
voice needs HTTPS on a phone, so test voice on localhost or with the real hub).
"""
from __future__ import annotations

import argparse
import asyncio
import json
import pathlib
import re
import secrets
import time

from aiohttp import WSMsgType, web

WEB_ROOT = pathlib.Path(__file__).resolve().parent.parent
APPS = [
    {"app_id": "3201907018807", "name": "Netflix"},
    {"app_id": "111299001912", "name": "YouTube"},
    {"app_id": "3201910019365", "name": "Prime Video"},
    {"app_id": "3201901017640", "name": "Disney+"},
    {"app_id": "3201606009684", "name": "Spotify"},
    {"app_id": "org.tizen.browser", "name": "Internet"},
]


def now_ms() -> int:
    return int(time.time() * 1000)


class MockHub:
    def __init__(self, secret: str, latency_ms: int = 60):
        self.secret = secret
        self.latency = latency_ms / 1000
        self.creds: dict[str, dict] = {}
        self.sockets: set[web.WebSocketResponse] = set()
        self.tv = {"power": "on", "volume": 12, "mute": False, "app": None, "input": "TV"}
        self.log: list[dict] = []  # every message received, for tests
        # TV keyboard (network_text) like the 2020 TU7000: text only while the TV reports its keyboard
        # open, and the TV commits the text at once and closes its keyboard (imeDone).
        self.kbd_method = "network_text"
        self.ime_open = True
        self.prompts: dict[str, asyncio.Future] = {}
        self.kbd_session = 0

    # ------------------------------------------------------------------ http
    def routes(self, app: web.Application) -> None:
        app.router.add_get("/v1/health", self.health)
        app.router.add_post("/v1/pair", self.pair)
        app.router.add_get("/v1/ws", self.ws)
        app.router.add_get("/v1/state", self.get_state)
        app.router.add_get("/v1/_log", self.get_log)  # test helper
        app.router.add_post("/v1/_ime", self.set_ime)  # test helper: {"open": false} = TV keyboard closed
        app.router.add_get("/", lambda r: web.FileResponse(WEB_ROOT / "index.html"))
        app.router.add_static("/", WEB_ROOT, show_index=False)

    async def health(self, _req):
        return web.json_response({"hub_id": "mock-hub", "version": "mock-0.1", "pairing_open": True})

    async def get_log(self, _req):
        return web.json_response(self.log)

    async def set_ime(self, req):
        self.ime_open = bool((await req.json()).get("open", True))
        return web.json_response({"open": self.ime_open})

    def _auth_header(self, req) -> dict | None:
        h = req.headers.get("Authorization", "")
        return self.creds.get(h[7:]) if h.startswith("Bearer ") else None

    async def get_state(self, req):
        if not self._auth_header(req):
            return web.json_response({"code": "E_AUTH", "msg": "pair again"}, status=401)
        return web.json_response(self.state_body())

    async def pair(self, req):
        try:
            body = await req.json()
        except Exception:
            return web.json_response({"code": "E_BAD_REQUEST", "msg": "json"}, status=400)
        given = str(body.get("secret") or body.get("code") or "").strip().replace("-", "").upper()
        if given != self.secret.replace("-", "").upper():
            return web.json_response({"code": "E_AUTH", "msg": "That code didn't work."}, status=401)
        cred = secrets.token_urlsafe(32)
        dev = {"device_id": "dev-" + secrets.token_hex(4), "role": "owner",
               "device_name": body.get("device_name", "phone")}
        self.creds[cred] = dev
        return web.json_response({**dev, "full_credential": cred, "quick_credential": secrets.token_urlsafe(32),
                                  "hub_id": "mock-hub", "tv_id": "mock-tv"})

    # ------------------------------------------------------------------ ws
    async def ws(self, req):
        # HUB_API.md: Authorization header (native app) or session.hello body.credential (browser).
        dev = self._auth_header(req)
        ws = web.WebSocketResponse(heartbeat=20)
        await ws.prepare(req)
        self.sockets.add(ws)
        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    m = json.loads(msg.data)
                except ValueError:
                    continue
                self.log.append(m)
                t, body, mid = m.get("t"), m.get("body") or {}, m.get("id")
                if dev is None:
                    bearer = body.get("credential") if t == "session.hello" else None
                    dev = self.creds.get(bearer) if bearer else None
                    if dev is None:
                        await self.send(ws, "error", {"code": "E_AUTH", "msg": "pair again", "retryable": False}, re=mid)
                        await ws.close(code=4401, message=b"auth")
                        break
                asyncio.create_task(self.handle(ws, dev, t, body, mid))
        finally:
            self.sockets.discard(ws)
        return ws

    async def send(self, ws, t, body, re=None):
        m = {"v": 1, "t": t, "body": body}
        if re:
            m["re"] = re
        if not ws.closed:
            await ws.send_str(json.dumps(m))

    async def broadcast_state(self):
        for ws in list(self.sockets):
            await self.send(ws, "state.update", self.state_body())

    def state_body(self):
        f = lambda v, src="mock": {"value": v, "source": src, "age_ms": 0}  # noqa: E731
        return {"tv_id": "mock-tv", "power": f(self.tv["power"]), "app": f(self.tv["app"]),
                "input": f(self.tv["input"]), "audio_output": f("tv_speaker"),
                "volume": f(self.tv["volume"], "upnp"), "mute": f(self.tv["mute"], "upnp"),
                "volume_mode": "absolute",
                "channels": {"samsung_ws": "ok", "samsung_rest": "ok", "upnp": "ok", "executor": "absent"},
                "running": None}

    async def result(self, ws, re, status, channel="samsung_ws", **extra):
        await self.send(ws, "cmd.result", {"status": status, "channel": channel,
                                           "timings_ms": {"queued": 1, "emitted": 9}, **extra}, re=re)

    async def handle(self, ws, dev, t, b, mid):
        await asyncio.sleep(self.latency)
        if t == "session.hello":
            await self.send(ws, "session.welcome", {"proto": [1], "hub_id": "mock-hub", "hub_version": "mock-0.1",
                                                    "tv_id": "mock-tv", "role": dev["role"], "hub_ms": now_ms(),
                                                    "device_id": dev["device_id"],
                                                    "caps": {"volume_mode": "absolute", "text_methods": ["network_text"],
                                                             "pointer": False, "tier2": True,
                                                             "inputs": [{"port": "HDMI1", "label": "PlayStation"},
                                                                        {"port": "HDMI2", "label": "Apple TV"},
                                                                        {"port": "HDMI3", "label": "HDMI3"}]}}, re=mid)
            await self.send(ws, "state.update", self.state_body())
        elif t == "ping":
            await self.send(ws, "pong", {"hub_ms": now_ms()}, re=mid)
        elif t == "tv.prewarm":
            await self.send(ws, "state.update", self.state_body())
        elif t == "cmd.key":
            if b.get("action") == "hold":
                return
            k = b.get("key")
            if b.get("action") in ("tap", "down"):
                if k == "volume_up":
                    self.tv["volume"] = min(100, self.tv["volume"] + 1)
                elif k == "volume_down":
                    self.tv["volume"] = max(0, self.tv["volume"] - 1)
                elif k == "mute":
                    self.tv["mute"] = not self.tv["mute"]
            if k == "bogus":
                await self.result(ws, mid, "unsupported")
                return
            await self.result(ws, mid, "sent_unverified")
            if k in ("volume_up", "volume_down", "mute"):
                await self.broadcast_state()
        elif t == "cmd.tool":
            st, extra = await self.tool(b.get("tool"), b.get("args") or {})
            await self.result(ws, mid, st, **extra)
            await self.broadcast_state()
        elif t == "cmd.pointer":
            if b.get("click"):
                await self.result(ws, mid, "sent_unverified")
        elif t in ("kbd.open", "kbd.set_method"):
            if t == "kbd.open":
                self.kbd_session += 1
                self.ime_open = True                  # as if the user opened a search box on the TV
            method = b.get("method") if t == "kbd.set_method" and b.get("method") != "auto" else "network_text"
            self.kbd_method = method
            await self.send(ws, "kbd.state", {"open": True, "trigger": "user", "method": method,
                                              "reason": "TV keyboard is open" if method == "network_text" else "chosen by you",
                                              "constraints": {"charset": "unicode", "max_len": 256},
                                              "kbd_session": str(self.kbd_session)}, re=mid)
        elif t == "kbd.close":
            await self.send(ws, "kbd.state", {"open": False, "trigger": "user", "kbd_session": b.get("kbd_session")})
        elif t == "cmd.text":
            n = len(b.get("text", ""))
            if self.kbd_method == "network_text" and not self.ime_open:   # the real hub's KEYBOARD_CLOSED
                await self.result(ws, mid, "failed", typed=0, of=n, detail=(
                    "The TV keyboard isn't open. Open a search box on the TV first; if one is already open, "
                    "close it and open it again. Apps with their own keyboard, like YouTube and Netflix, "
                    "can't take phone typing."), data={"delivered": False, "method": "network_text", "ime_open": False})
                return
            if self.kbd_method == "network_text" and n:                     # committed at once: field closes
                self.ime_open = False
                await self.send(ws, "kbd.state", {"open": False, "trigger": "tv", "kbd_session": b.get("kbd_session")})
            await self.result(ws, mid, "sent_unverified", typed=n, of=n)
        elif t == "nl.request":
            await self.nl(ws, b, mid)
        elif t == "nl.answer":
            fut = self.prompts.pop(b.get("prompt_id"), None)
            if fut and not fut.done():
                fut.set_result(b.get("choice"))
        elif t == "nl.cancel":
            for pid, fut in list(self.prompts.items()):
                if pid.startswith(str(b.get("utt"))):
                    self.prompts.pop(pid)
                    if not fut.done():
                        fut.set_result("__cancel__")
        elif t in ("listen.start", "listen.stop", "nl.final"):
            pass
        else:
            await self.send(ws, "error", {"code": "E_BAD_REQUEST", "msg": f"unknown t {t}", "retryable": False}, re=mid)

    async def tool(self, name, a):
        tv = self.tv
        if name == "power":
            tv["power"] = a.get("state")
            return "verified", {"channel": "samsung_rest"}
        if name == "set_volume":
            tv["volume"] = int(a.get("level", 0))
            return "verified", {"channel": "upnp"}
        if name == "adjust_volume":
            tv["volume"] = max(0, min(100, tv["volume"] + int(a.get("delta", 0))))
            return "verified", {"channel": "upnp"}
        if name == "mute":
            on = a.get("on")
            tv["mute"] = (not tv["mute"]) if on == "toggle" else bool(on)
            return "verified", {"channel": "upnp"}
        if name == "launch_app":
            q = str(a.get("app", "")).lower()
            hit = next((x for x in APPS if x["app_id"].lower() == q or x["name"].lower() == q), None)
            if not hit:
                return "failed", {"detail": f"No app called {a.get('app')}"}
            tv["app"] = hit["name"]
            return "verified", {"channel": "samsung_rest"}
        if name == "list_apps":
            return "verified", {"channel": "samsung_rest", "data": {"apps": APPS}}
        if name == "switch_input":
            tv["input"] = a.get("source")
            return "sent_unverified", {}
        return "sent_unverified", {}

    async def nl(self, ws, b, mid):
        utt, text = b.get("utt") or mid, (b.get("text") or "").strip().lower()
        ret = lambda st, steps, **kw: self.send(ws, "nl.result", {"utt": utt, "status": st, "steps": steps,  # noqa: E731
                                                                  "timings_ms": {"total": 120}, **kw}, re=mid)
        if m := re.fullmatch(r"(?:set )?volume (?:to )?(\d+)", text):
            await self.send(ws, "nl.route", {"utt": utt, "tier": 1, "understood": f"Set volume to {m[1]}"})
            prev = self.tv["volume"]
            await self.tool("set_volume", {"level": int(m[1])})
            await self.broadcast_state()
            await ret("verified", [{"n": 1, "status": "verified", "channel": "upnp"}], text=f"Volume is {m[1]}",
                      undo={"text": "undo", "understood": f"Set volume back to {prev}"})
        elif m := re.fullmatch(r"(?:open|launch|start) (.+)", text):
            await self.send(ws, "nl.route", {"utt": utt, "tier": 1, "understood": f"Open {m[1].title()}"})
            st, extra = await self.tool("launch_app", {"app": m[1]})
            await self.broadcast_state()
            await ret(st, [{"n": 1, "status": st, "channel": "samsung_rest"}], **({"detail": extra["detail"]} if "detail" in extra else {}))
        elif text in ("mute", "unmute"):
            await self.send(ws, "nl.route", {"utt": utt, "tier": 1, "understood": text.title()})
            await self.tool("mute", {"on": text == "mute"})
            await self.broadcast_state()
            await ret("verified", [{"n": 1, "status": "verified", "channel": "upnp"}])
        elif text == "undo":
            await self.send(ws, "nl.route", {"utt": utt, "tier": 1, "understood": "Undo"})
            await ret("verified", [{"n": 1, "status": "verified", "channel": "upnp"}], text="Undone")
        elif text in ("play something", "which app"):
            await self.send(ws, "nl.route", {"utt": utt, "tier": 2, "understood": "Needs a choice"})
            await self.send(ws, "nl.ask", {"utt": utt, "prompt_id": f"{utt}:a", "text": "Which app?",
                                           "options": ["open Netflix", "open YouTube"], "expires_ms": 30000})
            await ret("needs_confirmation", [], text="Asked which app")
        elif text == "search youtube":
            await self.send(ws, "nl.route", {"utt": utt, "tier": 1, "understood": "Search YouTube"})
            await self.send(ws, "kbd.state", {"open": True, "trigger": "flow", "method": "network_text",
                                              "reason": "no recipe", "constraints": {"charset": "any", "max_len": 256},
                                              "kbd_session": "k-flow", "prefill": "lo-fi"})
            await ret("sent_unverified", [{"n": 1, "status": "verified"}], text="Opened YouTube; type your search")
        elif text == "busy":
            await self.send(ws, "error", {"code": "E_BUSY", "msg": "busy", "retryable": True}, re=mid)
        elif "game mode" in text or "search" in text:
            await self.send(ws, "nl.route", {"utt": utt, "tier": 2, "understood": "Turn on Game Mode (menu path)"})
            steps = [{"n": 1, "summary": "Open settings"}, {"n": 2, "summary": "Go to Game Mode"}, {"n": 3, "summary": "Press OK"}]
            await self.send(ws, "nl.plan", {"utt": utt, "steps": steps})
            await asyncio.sleep(0.2)
            await self.send(ws, "nl.progress", {"utt": utt, "n": 1, "status": "sent_unverified"})
            await asyncio.sleep(0.2)
            await self.send(ws, "nl.progress", {"utt": utt, "n": 2, "status": "sent_unverified"})
            pid = f"{utt}:1"
            fut = asyncio.get_running_loop().create_future()
            self.prompts[pid] = fut
            await self.send(ws, "nl.confirm", {"utt": utt, "prompt_id": pid, "text": "Is Game Mode shown as On?",
                                               "options": ["It's On", "It's Off"], "expires_ms": 30000})
            try:
                choice = await asyncio.wait_for(fut, 30)
            except asyncio.TimeoutError:
                choice = None
            if choice in (None, "__cancel__"):
                await ret("cancelled", [{"n": 1, "status": "sent_unverified"}, {"n": 2, "status": "sent_unverified"}],
                          reason="prompt_timeout" if choice is None else "user")
                return
            st3 = "cancelled" if choice == "It's On" else "sent_unverified"
            await ret("sent_unverified", [{"n": 1, "status": "sent_unverified"}, {"n": 2, "status": "sent_unverified"},
                                          {"n": 3, "status": st3}])
        else:
            await self.send(ws, "nl.route", {"utt": utt, "tier": 2, "understood": "I can't do that yet"})
            await ret("unsupported", [], detail="No tool matches that request")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--secret", default=None)
    ap.add_argument("--latency-ms", type=int, default=60)
    a = ap.parse_args()
    secret = a.secret or "-".join(secrets.token_hex(2).upper() for _ in range(3))
    hub = MockHub(secret, a.latency_ms)
    app = web.Application()
    hub.routes(app)
    print(f"mock hub on http://localhost:{a.port}/  pairing code: {secret}", flush=True)
    print(f"pairing link: http://localhost:{a.port}/#pair={secret}", flush=True)
    web.run_app(app, host=a.host, port=a.port, print=None)


if __name__ == "__main__":
    main()
