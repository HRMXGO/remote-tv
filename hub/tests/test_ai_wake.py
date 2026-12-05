"""AI on demand ([ai.wake]): wake the AI computer's manager when a phone opens the remote, keep it
awake while one stays connected, explain a sleeping model in Tier 2, expose `ai` in state.update.
The manager is a fake aiohttp server speaking the fixed contract (POST /wake, GET /status)."""
from __future__ import annotations

import asyncio
import socket
import time
from contextlib import asynccontextmanager

import pytest
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from _brain_util import Rec, send, start_hub
from remotetv.ai import AIWaker, LLMPlanner, build_planner, build_waker
from remotetv.ai.planner import FAIL_MESSAGE, UNREACHABLE_MESSAGE
from remotetv.ai.providers.base import ProviderError
from remotetv.ai.providers.mock import ScriptedProvider
from remotetv.ai.wake import MESSAGES
from remotetv.api.server import HubServer
from remotetv.core.hub import Hub

pytestmark = pytest.mark.asyncio

SENTENCE = "make the picture warmer"      # Tier 1 declines it: goes to the planner


class FakeManager:
    def __init__(self, state: str = "starting") -> None:
        self.state = state
        self.wakes: list[float] = []
        self.statuses = 0
        self.in_flight = 0
        self.delay_s = 0.0          # > the waker's timeout_s: a manager that never answers in time
        self.release = asyncio.Event()      # ends delayed answers when the test is done
        self.reply: web.Response | None = None

    async def _answer(self) -> web.StreamResponse:
        self.in_flight += 1
        try:
            if self.delay_s:
                try:
                    await asyncio.wait_for(self.release.wait(), self.delay_s)
                except asyncio.TimeoutError:
                    pass
            return self.reply or web.json_response({"state": self.state, "since": 1796400000, "detail": "vllm"})
        finally:
            self.in_flight -= 1

    async def wake(self, request: web.Request) -> web.StreamResponse:
        self.wakes.append(time.monotonic())
        return await self._answer()

    async def status(self, request: web.Request) -> web.StreamResponse:
        self.statuses += 1
        return await self._answer()


@asynccontextmanager
async def manager(state: str = "starting"):
    mgr = FakeManager(state)
    app = web.Application()
    app.router.add_post("/wake", mgr.wake)
    app.router.add_get("/status", mgr.status)
    server = TestServer(app)
    await server.start_server()
    try:
        yield mgr, str(server.make_url("/"))
    finally:
        mgr.release.set()
        await server.close()


def closed_port_url() -> str:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return f"http://127.0.0.1:{port}"


def down_planner(url: str | None, **wake) -> LLMPlanner:
    """Tier 2 whose only model refuses the connection (vLLM not running), plus [ai.wake]."""
    down = ScriptedProvider(lambda *_: ProviderError("connection refused"), name="spark")
    waker = build_waker({"url": url, "timeout_s": 0.5, **wake}) if url else None
    return LLMPlanner([down], policy="local_only", waker=waker)


async def wait_for(pred, timeout=3.0):
    t0 = time.monotonic()
    while not pred():
        if time.monotonic() - t0 > timeout:
            raise AssertionError("condition not met")
        await asyncio.sleep(0.01)


# ---- config -----------------------------------------------------------------------------
async def test_build_waker_config():
    assert build_waker(None) is None
    w = build_waker({"url": "http://100.x.y.z:8090/"})
    assert (w.url, w.keepalive_s, w.timeout_s, w.state) == ("http://100.x.y.z:8090", 300.0, 3.0, "off")
    w = build_waker({"url": "http://h:1", "keepalive_s": 60, "timeout_s": 1.5})
    assert (w.keepalive_s, w.timeout_s) == (60.0, 1.5)
    for bad in ({"url": "http://h:1", "keepalive": 60}, {}, {"url": "h:8090"}, {"url": "http://h", "timeout_s": 0}):
        with pytest.raises(ValueError):
            build_waker(bad)
    assert build_planner({"providers": [{"name": "offline", "kind": "mock"}]}).waker is None
    pl = build_planner({"providers": [{"name": "offline", "kind": "mock"}], "wake": {"url": "http://h:1"}})
    assert isinstance(pl.waker, AIWaker)
    with pytest.raises(ValueError, match="unknown keys"):
        build_planner({"providers": [], "wake": {"url": "http://h:1", "urll": "x"}})


# ---- the waker on its own -----------------------------------------------------------------
async def test_waker_states_last_known_and_never_raises():
    async with manager("starting") as (mgr, url):
        seen: list[str] = []
        w = AIWaker(url, timeout_s=0.3, on_change=seen.append)
        assert await w.wake() == "starting" and len(mgr.wakes) == 1
        assert (w.detail, w.since) == ("vllm", 1796400000.0) and w.checked_at is not None
        mgr.state = "ready"
        assert await w.status() == "ready" and len(mgr.wakes) == 1 and mgr.statuses == 1
        assert await w.status() == "ready" and seen == ["starting", "ready"]     # changes only
        mgr.reply = web.Response(status=500, text="boom")
        assert await w.wake() == "unreachable" and "HTTP 500" in w.detail
        mgr.reply = web.json_response({"state": "sleeping"})
        assert await w.wake() == "unreachable"
        mgr.reply = web.Response(text="not json")
        assert await w.status() == "unreachable"
        mgr.reply, mgr.delay_s = None, 5.0                  # answers too late
        t0 = time.monotonic()
        assert await w.wake() == "unreachable" and time.monotonic() - t0 < 1.0
        await w.close()
    w = AIWaker(closed_port_url(), timeout_s=0.5)          # nothing listening
    assert await w.wake() == "unreachable" and await w.status() == "unreachable"
    await w.close()
    w = AIWaker("http://no-such-host.invalid:8090", timeout_s=0.5)
    assert await w.wake() == "unreachable"
    await w.close()


# ---- wake when the remote opens, keepalive while it stays open ------------------------------
async def test_wake_on_session_add_and_ai_state_in_state_update(tmp_path):
    async with manager("starting") as (mgr, url):
        hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=60))
        try:
            assert hub.state.update_body()["ai"] == "off" and not mgr.wakes   # nobody has the remote open
            a = Rec("dev_a", hub=hub)
            hub.coordinator.add_session(a)
            await wait_for(lambda: len(mgr.wakes) == 1)
            await wait_for(lambda: any(b.get("ai") == "starting" for b in a.of("state.update")))
            assert hub.state.update_body()["ai"] == "starting"
            assert set(hub.state.update_body(reduced=True)) == {"tv_id", "power", "volume", "mute"}
            hub.coordinator.add_session(Rec("dev_b", hub=hub))            # another phone: wake again
            await wait_for(lambda: len(mgr.wakes) == 2)
        finally:
            await hub.stop()


async def test_keepalive_only_while_a_session_is_connected(tmp_path):
    async with manager("ready") as (mgr, url):
        hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=0.1))
        try:
            await asyncio.sleep(0.3)
            assert not mgr.wakes                                          # no phone: no wakes
            s = Rec()
            hub.coordinator.add_session(s)
            await asyncio.sleep(0.65)
            n = len(mgr.wakes)
            assert 4 <= n <= 8, n                                         # ~every 0.1 s
            gaps = [b - a for a, b in zip(mgr.wakes, mgr.wakes[1:])]
            assert min(gaps) >= 0.09, gaps
            hub.coordinator.remove_session(s)
            await asyncio.sleep(0.15)                                     # at most one more
            n = len(mgr.wakes)
            await asyncio.sleep(0.5)
            assert len(mgr.wakes) == n and mgr.statuses == 0              # quiet; the manager will unload
            hub.coordinator.add_session(s)                                # remote opened again
            await wait_for(lambda: len(mgr.wakes) == n + 1)
        finally:
            await hub.stop()


async def test_status_polled_while_the_model_loads(tmp_path, monkeypatch):
    monkeypatch.setattr(Hub, "AI_LOADING_POLL_S", 0.05)
    async with manager("starting") as (mgr, url):
        hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=60))
        try:
            s = Rec()
            hub.coordinator.add_session(s)
            await wait_for(lambda: mgr.statuses >= 2)
            mgr.state = "ready"
            await wait_for(lambda: hub.state.ai == "ready")
            await wait_for(lambda: any(b.get("ai") == "ready" for b in s.of("state.update")))
            n = mgr.statuses
            await asyncio.sleep(0.3)
            assert mgr.statuses == n and len(mgr.wakes) == 1              # ready: back to keepalive only
        finally:
            await hub.stop()


async def test_wss_session_hello_wakes_the_ai(tmp_path):
    async with manager("starting") as (mgr, url):
        hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=60))
        srv = HubServer(hub)
        client = TestClient(TestServer(srv.build_app()))
        await client.start_server()
        try:
            r = await client.post("/v1/pair", json={"secret": srv.pairing.open()[0]})
            cred = await r.json()
            ws = await client.ws_connect("/v1/ws")
            await ws.send_json({"v": 1, "t": "session.hello", "id": "h1",
                                "body": {"proto": [1], "credential": cred["full_credential"]}})
            first = None
            while first is None:
                m = await asyncio.wait_for(ws.receive_json(), 3)
                if m["t"] == "state.update":
                    first = m["body"]
            assert first["ai"] in ("off", "starting")
            await wait_for(lambda: len(mgr.wakes) == 1)
            while (m := await asyncio.wait_for(ws.receive_json(), 3))["body"].get("ai") != "starting":
                pass
            await ws.close()
        finally:
            await client.close()
            await hub.stop()


# ---- Tier 2 when the model isn't ready ------------------------------------------------------
@pytest.mark.parametrize("state", ["off", "starting", "ready", "failed"])
async def test_tier2_says_what_the_ai_is_doing(tmp_path, state):
    async with manager(state) as (mgr, url):
        hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=60))
        try:
            s = Rec()                                                     # not a session: no keepalive wakes
            await send(hub, s, "nl.request", {"utt": "u1", "text": SENTENCE})
            r = s.last("nl.result")
            assert r["status"] == "failed" and r["text"] == MESSAGES[state]
            assert len(mgr.wakes) == 1 and hub.state.ai == state          # the planner woke it, once
        finally:
            await hub.stop()


async def test_tier2_messages_exact_text():
    assert MESSAGES["starting"] == MESSAGES["off"] == (
        'The AI is waking up (about a minute). Simple commands like "open netflix" work now.')
    assert MESSAGES["ready"] == "The AI just became ready. Please try again."
    assert MESSAGES["failed"] == 'The AI couldn\'t start. Simple commands like "open netflix" still work.'
    assert MESSAGES["unreachable"] == (
        'The AI computer is off or offline. Simple commands like "open netflix" still work.')


async def test_tier2_manager_unreachable_and_tier1_never_waits(tmp_path):
    async with manager("ready") as (mgr, url):
        mgr.delay_s = 10.0                                                # Spark asleep: never answers
        tv_hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=60))
        try:
            s = Rec(hub=tv_hub)
            tv_hub.coordinator.add_session(s)
            await wait_for(lambda: mgr.in_flight == 1)                    # session wake hanging
            t0 = time.monotonic()
            await send(tv_hub, s, "nl.request", {"utt": "u1", "text": "volume 20"})
            await send(tv_hub, s, "cmd.key", {"key": "home", "action": "tap"})
            assert time.monotonic() - t0 < 0.3
            assert s.last("nl.result")["status"] == "verified" and tv_hub.driver.volume == 20
            assert s.last("cmd.result")["status"] in ("verified", "sent_unverified")
            t0 = time.monotonic()
            await send(tv_hub, s, "nl.request", {"utt": "u2", "text": SENTENCE})
            assert s.last("nl.result")["text"] == MESSAGES["unreachable"]
            assert time.monotonic() - t0 < 1.5                            # one wake, bounded by timeout_s
        finally:
            await tv_hub.stop()
    hub = await start_hub(tmp_path, planner=down_planner(closed_port_url(), keepalive_s=60))
    try:
        s = Rec()
        await send(hub, s, "nl.request", {"utt": "u3", "text": SENTENCE})
        assert s.last("nl.result")["text"] == MESSAGES["unreachable"] and hub.state.ai == "unreachable"
    finally:
        await hub.stop()


async def test_tier2_wake_stays_within_the_planning_budget():
    from remotetv.interfaces import TVState
    async with manager("starting") as (mgr, url):
        mgr.delay_s = 10.0                                                # manager hangs
        slow = ScriptedProvider(lambda *_: ProviderError("timed out", kind="timeout"), name="spark", delay_s=0.3)
        pl = LLMPlanner([slow], policy="local_only", deadline_s=0.6, waker=AIWaker(url, timeout_s=3))
        t0 = time.monotonic()
        r = await pl.plan_detailed(SENTENCE, TVState(), [])
        assert r.message == MESSAGES["unreachable"] and len(mgr.wakes) == 1
        assert time.monotonic() - t0 < 0.9                                # not 0.3 + 3 s
        spent = ScriptedProvider([], name="spark", delay_s=5.0)           # times out at the deadline
        pl2 = LLMPlanner([spent], policy="local_only", deadline_s=0.4, waker=AIWaker(url, timeout_s=3))
        r = await pl2.plan_detailed(SENTENCE, TVState(), [])
        assert r.message == UNREACHABLE_MESSAGE and len(mgr.wakes) == 1   # no budget left: no wake
        await pl.close()
        await pl2.close()


async def test_tier2_bad_plan_does_not_wake(tmp_path):
    async with manager("ready") as (mgr, url):
        bad = ScriptedProvider(lambda *_: [("format_disk", {})], name="spark")   # answered, unsafely
        pl = LLMPlanner([bad], policy="local_only", waker=build_waker({"url": url}))
        hub = await start_hub(tmp_path, planner=pl)
        try:
            s = Rec()
            await send(hub, s, "nl.request", {"utt": "u1", "text": SENTENCE})
            assert s.last("nl.result")["text"] == FAIL_MESSAGE and not mgr.wakes
        finally:
            await hub.stop()


# ---- off by default; config path; shutdown ----------------------------------------------------
async def test_feature_off_without_ai_wake(tmp_path):
    ai = {"planner": "auto", "policy": "local_only",
          "providers": [{"name": "spark", "kind": "openai_compat", "base_url": closed_port_url() + "/v1",
                         "model": "inkling-2-mini", "local": True, "timeout_s": 1}]}
    hub = await start_hub(tmp_path, planner="auto", ai=ai)
    try:
        assert hub.planner is not None and hub.waker is None and hub._ai_task is None
        assert hub.state.update_body()["ai"] == "none"
        assert not any(line.startswith("AI wake") for line in hub.component_report())
        s = Rec()
        hub.coordinator.add_session(s)
        await send(hub, s, "nl.request", {"utt": "u1", "text": SENTENCE})
        assert s.last("nl.result")["text"] == UNREACHABLE_MESSAGE            # unchanged message
        assert hub.state.update_body()["ai"] == "none"
    finally:
        await hub.stop()


async def test_config_path_and_typo_disables_tier2_loudly(tmp_path):
    async with manager("starting") as (mgr, url):
        ai = {"planner": "auto", "policy": "local_only",
              "providers": [{"name": "spark", "kind": "openai_compat", "base_url": closed_port_url() + "/v1",
                             "model": "inkling-2-mini", "local": True, "timeout_s": 1}],
              "wake": {"url": url, "keepalive_s": 60, "timeout_s": 1}}
        hub = await start_hub(tmp_path, planner="auto", ai=ai)
        try:
            assert hub.waker is not None and hub.waker.keepalive_s == 60
            assert any(line.startswith("AI wake   : ON") for line in hub.component_report())
            s = Rec()
            await send(hub, s, "nl.request", {"utt": "u1", "text": SENTENCE})
            assert s.last("nl.result")["text"] == MESSAGES["starting"] and len(mgr.wakes) == 1
        finally:
            await hub.stop()
        assert hub.waker._session is None or hub.waker._session.closed
        bad = await start_hub(tmp_path, planner="auto", ai={**ai, "wake": {"url": url, "keep_alive": 60}})
        try:
            assert bad.planner is None and "unknown keys" in bad.components["planner"]
        finally:
            await bad.stop()


async def test_hub_stop_cancels_keepalive_promptly(tmp_path):
    async with manager("ready") as (mgr, url):
        mgr.delay_s = 30.0
        hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=60, timeout_s=20))
        hub.coordinator.add_session(Rec())
        await wait_for(lambda: mgr.in_flight == 1)                        # a wake stuck in flight
        task = hub._ai_task
        t0 = time.monotonic()
        await hub.stop()
        assert time.monotonic() - t0 < 0.5 and task.done() and hub._ai_task is None
    async with manager("ready") as (mgr, url):                            # idle task (no phone yet)
        hub = await start_hub(tmp_path, planner=down_planner(url, keepalive_s=60))
        task = hub._ai_task
        t0 = time.monotonic()
        await hub.stop()
        assert time.monotonic() - t0 < 0.5 and task.cancelled()
