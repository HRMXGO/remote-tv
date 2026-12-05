"""Hub API over HTTP + WebSocket (plan 8.2, 9.1, 9.3), served by aiohttp test server."""
from __future__ import annotations

import asyncio
import json
import time
from contextlib import asynccontextmanager

import pytest
from aiohttp import ClientSession, WSCloseCode, WSMsgType
from aiohttp.test_utils import TestClient, TestServer
from aiohttp.web import AppRunner, TCPSite

from _brain_util import start_hub
from remotetv.api.server import HubServer
from remotetv.core.fakes import FakeTV

pytestmark = pytest.mark.asyncio


@asynccontextmanager
async def served(tmp_path, tv=None, web_root=None):
    hub = await start_hub(tmp_path, tv or FakeTV())
    srv = HubServer(hub)
    if web_root:
        srv.web_root = web_root
    client = TestClient(TestServer(srv.build_app()))
    await client.start_server()
    try:
        yield hub, srv, client
    finally:
        await client.close()
        await hub.stop()


async def pair(srv, client, **kw):
    secret, code = srv.pairing.open()[0], srv.pairing.code
    body = {"device_name": "Test iPhone"}
    body.update(kw or {"secret": secret})
    r = await client.post("/v1/pair", json=body)
    return r.status, await r.json()


async def recv(ws, t, timeout=3.0):
    while True:
        m = await asyncio.wait_for(ws.receive_json(), timeout=timeout)
        if m["t"] == t:
            return m


async def test_health_and_pairing_with_secret(tmp_path):
    async with served(tmp_path) as (hub, srv, client):
        r = await client.get("/v1/health")
        h = await r.json()
        assert r.status == 200 and h["hub_id"] == "hub_test" and h["pairing_open"] is False
        r = await client.post("/v1/pair", json={"secret": "x"})
        assert r.status == 401
        status, body = await pair(srv, client)
        assert status == 200 and body["role"] == "owner" and len(body["full_credential"]) >= 40
        # single use
        r = await client.post("/v1/pair", json={"secret": "anything"})
        assert r.status == 401
        # stored hashed only
        raw = (tmp_path / "data" / "secrets" / "devices.json").read_text()
        assert body["full_credential"] not in raw


async def test_pairing_with_human_code_and_rate_limit(tmp_path):
    async with served(tmp_path) as (hub, srv, client):
        srv.pairing.open()
        code = srv.pairing.code
        r = await client.post("/v1/pair", json={"code": f"{code[:4].lower()}-{code[4:]}", "device_name": "P"})
        assert r.status == 200
        statuses = []
        for _ in range(7):
            r = await client.post("/v1/pair", json={"code": "WRONG-CODE"})
            statuses.append(r.status)
        assert 429 in statuses


async def test_auth_required_and_quick_credential_limits(tmp_path):
    async with served(tmp_path) as (hub, srv, client):
        r = await client.get("/v1/state")
        assert r.status == 401 and (await r.json())["code"] == "E_AUTH"
        _, cred = await pair(srv, client)
        full = {"Authorization": f"Bearer {cred['full_credential']}"}
        quick = {"Authorization": f"Bearer {cred['quick_credential']}"}
        r = await client.get("/v1/state", headers=full)
        st = await r.json()
        assert r.status == 200 and "channels" in st and st["power"]["value"] == "on"
        r = await client.get("/v1/state", headers=quick)
        assert set(await r.json()) == {"tv_id", "power", "volume", "mute"}
        r = await client.post("/v1/command", headers=quick, json={"id": "q1", "kind": "key", "key": "home"})
        assert r.status == 403
        r = await client.post("/v1/quick", headers=quick, json={"id": "q2", "action": "mute_toggle"})
        assert r.status == 200 and (await r.json())["state"]["mute"] is True
        r = await client.post("/v1/command", headers=full, json={"id": "c1", "kind": "text", "text": "volume 30"})
        b = await r.json()
        assert r.status == 200 and b["status"] == "verified" and hub.driver.volume == 30
        r = await client.get("/v1/apps", headers=full)
        assert any(a["name"] == "Netflix" for a in (await r.json())["apps"])


async def test_host_allowlist_and_origin(tmp_path):
    async with served(tmp_path) as (hub, srv, client):
        r = await client.get("/v1/health", headers={"Host": "evil.example.com"})
        assert r.status == 421
        r = await client.get("/v1/health", headers={"Host": "hub_test.local:8443"})
        assert r.status == 200
        r = await client.get("/v1/health", headers={"Host": "[fe80::1%25en0]:8443"})
        assert r.status == 421
        r = await client.get("/v1/health", headers={"Origin": "https://evil.example.com"})
        assert r.status == 403
        host = f"127.0.0.1:{client.port}"
        r = await client.get("/v1/health", headers={"Host": host, "Origin": f"http://{host}"})
        assert r.status == 200


async def test_websocket_session_flow(tmp_path):
    tv = FakeTV(volume=10)
    async with served(tmp_path, tv) as (hub, srv, client):
        _, cred = await pair(srv, client)
        ws = await client.ws_connect("/v1/ws")
        await ws.send_json({"v": 1, "t": "cmd.key", "id": "early", "body": {"key": "mute"}})
        e = await recv(ws, "error")
        assert e["body"]["code"] == "E_AUTH"
        await ws.close()

        ws = await client.ws_connect("/v1/ws")
        await ws.send_json({"v": 1, "t": "session.hello", "id": "h1",
                            "body": {"proto": [1], "device_name": "Web", "credential": cred["full_credential"]}})
        w = await recv(ws, "session.welcome")
        assert w["re"] == "h1" and w["body"]["hub_id"] == "hub_test" and "volume_up" in w["body"]["caps"]["keys"]
        assert (await recv(ws, "state.update"))["body"]["tv_id"] == "tv_01"
        await ws.send_json({"v": 1, "t": "ping", "id": "p1"})
        assert "hub_ms" in (await recv(ws, "pong"))["body"]
        await ws.send_json({"v": 1, "t": "cmd.key", "id": "k1", "body": {"key": "volume_up", "action": "tap"}})
        r = await recv(ws, "cmd.result")
        assert r["re"] == "k1" and r["body"]["status"] == "sent_unverified" and tv.keys == ["KEY_VOLUP"]
        await ws.send_json({"v": 1, "t": "nl.request", "id": "n1", "body": {"utt": "u1", "text": "open netflix", "source": "typed"}})
        res = await recv(ws, "nl.result")
        assert res["body"]["status"] == "verified" and tv.app == "3201907018807"
        await ws.send_str("not json")
        assert (await recv(ws, "error"))["body"]["code"] == "E_BAD_REQUEST"
        await ws.close()


async def test_websocket_bearer_header(tmp_path):
    async with served(tmp_path) as (hub, srv, client):
        _, cred = await pair(srv, client)
        ws = await client.ws_connect("/v1/ws", headers={"Authorization": f"Bearer {cred['full_credential']}"})
        await ws.send_json({"v": 1, "t": "session.hello", "id": "h", "body": {"proto": [1]}})
        assert (await recv(ws, "session.welcome"))["body"]["role"] == "owner"
        await ws.close()
        ws = await client.ws_connect("/v1/ws")
        await ws.send_json({"v": 1, "t": "session.hello", "id": "h", "body": {"proto": [2], "credential": cred["full_credential"]}})
        assert (await recv(ws, "error"))["body"]["code"] == "E_PROTO_VERSION"
        await ws.close()


async def test_static_web_served(tmp_path):
    web = tmp_path / "web"
    web.mkdir()
    (web / "index.html").write_text("<!doctype html><title>t</title>hello-web")
    (web / "app.js").write_text("console.log(1)")
    async with served(tmp_path, web_root=web) as (hub, srv, client):
        r = await client.get("/")
        assert r.status == 200 and "hello-web" in await r.text()
        r = await client.get("/app.js")
        assert r.status == 200
        r = await client.get("/../secrets/devices.json")
        assert r.status in (403, 404)


async def test_shutdown_closes_open_sessions(tmp_path):
    """Ctrl-C with a phone connected: aiohttp stops reading every connection before on_shutdown,
    so the hub must close the session itself (GOING_AWAY) and cancel its in-flight frames; left
    alone, runner.cleanup() waited for the heartbeat (~45 s). aiohttp's default 60 s
    shutdown_timeout here, so only HubServer.close_sessions can make this fast."""
    tv = FakeTV()
    hub = await start_hub(tmp_path, tv)
    srv = HubServer(hub)
    runner = AppRunner(srv.build_app(), access_log=None)
    await runner.setup()
    await TCPSite(runner, "127.0.0.1", 0).start()
    url = f"http://127.0.0.1:{runner.addresses[0][1]}"
    try:
        async with ClientSession() as http:
            r = await http.post(url + "/v1/pair", json={"secret": srv.pairing.open()[0]})
            cred = await r.json()
            ws = await http.ws_connect(url + "/v1/ws")
            await ws.send_json({"v": 1, "t": "session.hello", "id": "h1",
                                "body": {"proto": [1], "device_name": "Web", "credential": cred["full_credential"]}})
            await recv(ws, "session.welcome")
            tv.key_delay_s = 60.0          # a command the TV is slow to take: still in flight at Ctrl-C
            await ws.send_json({"v": 1, "t": "cmd.key", "id": "k1", "body": {"key": "up", "action": "tap"}})
            await asyncio.sleep(0.2)
            assert srv._tasks and srv._sockets
            t0 = time.monotonic()
            await asyncio.wait_for(runner.cleanup(), 5.0)
            assert time.monotonic() - t0 < 3.0
            while (msg := await asyncio.wait_for(ws.receive(), 3.0)).type not in (
                    WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.ERROR):
                pass
            assert msg.type == WSMsgType.CLOSE and msg.data == WSCloseCode.GOING_AWAY, msg
            assert not srv._tasks and not srv._sockets and not hub.coordinator.sessions
    finally:
        if runner.server is not None:
            await runner.cleanup()
        await hub.stop()


def test_json_frames_compact():
    from remotetv.api.server import WsSession

    class W:
        closed = False
        sent: list[str] = []

        async def send_str(self, s):
            self.sent.append(s)
    w = W()
    asyncio.run(WsSession(w, "d", "n", "owner").send("pong", {"hub_ms": 1}, re="x"))
    assert json.loads(w.sent[0]) == {"v": 1, "t": "pong", "re": "x", "body": {"hub_ms": 1}}
