"""Start the whole system as real processes for end-to-end tests (not collected).

    sim      python -m sim --port-base B             (Samsung TV simulator, repo root)
    executor python -m remotetv_exec --mock --mock-sim http://127.0.0.1:B   (optional)
    hub      python -m remotetv --config <tmp>/config.toml --pair         (TLS on)
    llm      in-process fake OpenAI-compatible server (/v1/chat/completions)

Nothing here touches a real TV or a cloud: the hub's TV is 127.0.0.1, its LLM is the fake.
"""
from __future__ import annotations

import asyncio
import contextlib
import itertools
import json
import os
import random
import re
import shutil
import socket
import sys
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

import aiohttp
from aiohttp import web

HUB_DIR = Path(__file__).resolve().parents[1]
REPO = HUB_DIR.parent
PY = sys.executable


def _tcp_free(port: int) -> bool:
    with socket.socket() as s:
        try:
            s.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False


def _udp_free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def free_sim_base() -> int:
    for _ in range(200):
        b = random.randrange(20000, 60000, 10)
        if all(_tcp_free(b + o) for o in (0, 1, 2, 197)) and _udp_free(b + 9):
            return b
    raise RuntimeError("no free port range for the simulator")


# ----------------------------------------------------------------------------- fake LLM
class FakeLLM:
    """OpenAI-compatible chat-completions server. `rules` map a substring of the user's request
    to the tool calls to return; anything else gets a plain-text answer (no tool call)."""

    def __init__(self) -> None:
        self.requests: list[dict[str, Any]] = []
        self.rules: list[tuple[str, list[tuple[str, dict[str, Any]]]]] = []
        self.port = 0
        self._runner: web.AppRunner | None = None

    @staticmethod
    def request_text(body: dict[str, Any]) -> str:
        users = [m.get("content") or "" for m in body.get("messages", []) if m.get("role") == "user"]
        last = users[-1] if users else ""
        m = re.search(r"<request>(.*?)</request>", last, re.S)
        return (m.group(1) if m else last).strip()

    async def _chat(self, request: web.Request) -> web.Response:
        body = await request.json()
        self.requests.append(body)
        text = self.request_text(body).casefold()
        for needle, calls in self.rules:
            if needle in text:
                msg = {"role": "assistant", "content": None, "tool_calls": [
                    {"id": f"call_{i}", "type": "function",
                     "function": {"name": n, "arguments": json.dumps(a)}} for i, (n, a) in enumerate(calls)]}
                return web.json_response({"id": "x", "object": "chat.completion", "model": body.get("model"),
                                          "choices": [{"index": 0, "message": msg, "finish_reason": "tool_calls"}]})
        msg = {"role": "assistant", "content": "Sorry, I can only help with the TV."}
        return web.json_response({"id": "x", "object": "chat.completion", "model": body.get("model"),
                                  "choices": [{"index": 0, "message": msg, "finish_reason": "stop"}]})

    async def start(self) -> None:
        app = web.Application()
        app.router.add_post("/v1/chat/completions", self._chat)
        self._runner = web.AppRunner(app, access_log=None)
        await self._runner.setup()
        self.port = free_port()
        await web.TCPSite(self._runner, "127.0.0.1", self.port).start()

    async def stop(self) -> None:
        if self._runner:
            await self._runner.cleanup()


# ----------------------------------------------------------------------------- processes
@dataclass
class Stack:
    tmp: Path
    sim_base: int
    hub_port: int
    llm: FakeLLM
    with_executor: bool
    procs: dict[str, asyncio.subprocess.Process] = field(default_factory=dict)
    output: dict[str, list[str]] = field(default_factory=dict)
    pairing: dict[str, str] = field(default_factory=dict)
    _tasks: list[asyncio.Task] = field(default_factory=list)
    http: aiohttp.ClientSession | None = None

    @property
    def hub_url(self) -> str:
        return f"https://127.0.0.1:{self.hub_port}"

    @property
    def sim_url(self) -> str:
        return f"http://127.0.0.1:{self.sim_base}"

    def log_text(self, name: str) -> str:
        return "".join(self.output.get(name, []))

    async def sim_state(self) -> dict[str, Any]:
        async with self.http.get(self.sim_url + "/_sim/state") as r:
            return await r.json()

    async def sim_log(self, since: int = 0) -> list[dict[str, Any]]:
        async with self.http.get(self.sim_url + f"/_sim/log?since={since}") as r:
            return await r.json()

    async def sim_post(self, path: str, body: dict[str, Any]) -> dict[str, Any]:
        async with self.http.post(self.sim_url + path, json=body) as r:
            return await r.json()

    async def wait_sim(self, pred: Callable[[dict[str, Any]], bool], timeout: float = 5.0) -> dict[str, Any]:
        loop = asyncio.get_running_loop()
        end = loop.time() + timeout
        st = await self.sim_state()
        while not pred(st):
            if loop.time() > end:
                raise AssertionError(f"simulator never reached the expected state: {st}")
            await asyncio.sleep(0.05)
            st = await self.sim_state()
        return st


def write_config(stack: Stack) -> Path:
    sock = stack.tmp / "exec.sock"
    cfg = f"""
[hub]
name = "e2e hub"
data_dir = "./data"
state_poll_s = 1.0

[server]
bind = "127.0.0.1"
port = {stack.hub_port}
tls = true
web_root = "{REPO / 'web'}"

[tv]
driver = "auto"
host = "127.0.0.1"
port_base = {stack.sim_base}
key_interval_ms = 20
pair_retry_s = 1.0

[executor]
client = "{'auto' if stack.with_executor else 'none'}"
socket = "{sock}"

[ai]
planner = "auto"
policy = "local_only"
deadline_s = 8.0

[[ai.providers]]
name = "fake-llm"
kind = "openai_compat"
base_url = "http://127.0.0.1:{stack.llm.port}/v1"
model = "fake-model"
tool_choice = "auto"

[profile]
landing = "home"
key_interval_ms = 20
cec_ivo_input_effect = "none"

[profile.wake]
evidence_timeout_ms = 8000
ws_wait_ms = 5000
ui_ready_ms = 100
poll_ms = 100

[[inputs]]
port = "HDMI1"
label = "PlayStation"
aliases = ["ps5"]
mechanism = "key"

[[inputs]]
port = "HDMI2"
label = "Xbox"
aliases = ["xbox"]
mechanism = "key"
"""
    p = stack.tmp / "config.toml"
    p.write_text(cfg)
    return p


async def _spawn(stack: Stack, name: str, args: list[str], cwd: Path) -> asyncio.subprocess.Process:
    env = {k: v for k, v in os.environ.items() if k not in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")}
    env["PYTHONUNBUFFERED"] = "1"
    proc = await asyncio.create_subprocess_exec(PY, *args, cwd=str(cwd), env=env,
                                                stdin=asyncio.subprocess.DEVNULL,
                                                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
    stack.procs[name] = proc
    buf = stack.output.setdefault(name, [])

    async def drain() -> None:
        assert proc.stdout
        async for line in proc.stdout:
            buf.append(line.decode(errors="replace"))
    stack._tasks.append(asyncio.get_running_loop().create_task(drain()))
    return proc


async def _wait_for(pred: Callable[[], bool], timeout: float, what: str, stack: Stack) -> None:
    loop = asyncio.get_running_loop()
    end = loop.time() + timeout
    while not pred():
        for n, p in stack.procs.items():
            if p.returncode is not None:
                raise RuntimeError(f"{n} exited ({p.returncode}) while waiting for {what}:\n{stack.log_text(n)}")
        if loop.time() > end:
            raise RuntimeError(f"timed out waiting for {what}:\n" +
                               "\n".join(f"--- {n}\n{stack.log_text(n)}" for n in stack.procs))
        await asyncio.sleep(0.05)


async def wait_until(pred: Callable[[], bool], timeout: float, what: str, stack: Stack) -> None:
    await _wait_for(pred, timeout, what, stack)


@contextlib.asynccontextmanager
async def running_stack(with_executor: bool = True, sim_args: tuple[str, ...] = (), wait_tv: bool = True):
    if not shutil.which("openssl"):
        import pytest
        pytest.skip("openssl CLI needed for the hub certificate and the simulator")
    tmp = Path(tempfile.mkdtemp(prefix="rtv-e2e-"))
    llm = FakeLLM()
    await llm.start()
    stack = Stack(tmp=tmp, sim_base=free_sim_base(), hub_port=free_port(), llm=llm, with_executor=with_executor)
    stack.http = aiohttp.ClientSession(connector=aiohttp.TCPConnector(ssl=False))
    try:
        await _spawn(stack, "sim", ["-m", "sim", "--port-base", str(stack.sim_base), "--wake-delay", "0.3", *sim_args], REPO)
        await _wait_for(lambda: "Samsung sim up" in stack.log_text("sim"), 20, "simulator", stack)
        if with_executor:
            await _spawn(stack, "exec", ["-m", "remotetv_exec", "--mock", "--mock-sim", stack.sim_url,
                                         "--socket", str(tmp / "exec.sock")], HUB_DIR)
            await _wait_for(lambda: (tmp / "exec.sock").exists(), 20, "executor socket", stack)
        cfg = write_config(stack)
        await _spawn(stack, "hub", ["-m", "remotetv", "--config", str(cfg), "--pair"], HUB_DIR)
        await _wait_for(lambda: "link:" in stack.log_text("hub") and "code:" in stack.log_text("hub"),
                        30, "hub pairing banner", stack)
        out = stack.log_text("hub")
        stack.pairing["code"] = re.search(r"code:\s+(\S+)", out).group(1)
        stack.pairing["secret"] = re.search(r"#pair=(\S+)", out).group(1)
        # the hub connects to the TV in the background; wait until it holds a token
        if wait_tv:
            await _wait_for(lambda: "-> connected" in stack.log_text("hub"), 20, "hub -> TV connection", stack)
        yield stack
    finally:
        for name in ("hub", "exec", "sim"):
            p = stack.procs.get(name)
            if p and p.returncode is None:
                p.terminate()
                try:
                    await asyncio.wait_for(p.wait(), 5)
                except asyncio.TimeoutError:
                    p.kill()
                    await p.wait()
        for t in stack._tasks:
            t.cancel()
        await stack.http.close()
        await llm.stop()
        shutil.rmtree(tmp, ignore_errors=True)


# ----------------------------------------------------------------------------- hub API client
class HubWS:
    """Minimal phone: one WSS session speaking HUB_API.md."""

    def __init__(self, stack: Stack, credential: str) -> None:
        self.stack = stack
        self.credential = credential
        self.ids = itertools.count(1)
        self.ws: aiohttp.ClientWebSocketResponse | None = None
        self.welcome: dict[str, Any] = {}
        self.states: list[dict[str, Any]] = []
        self.answer = "yes"

    async def __aenter__(self) -> "HubWS":
        self.ws = await self.stack.http.ws_connect(self.stack.hub_url + "/v1/ws",
                                                  headers={"Origin": self.stack.hub_url})
        hid = await self._send("session.hello", {"proto": [1], "app_version": "e2e", "device_name": "e2e phone",
                                                 "locale": "en-US", "credential": self.credential})
        frames = await self._until(hid, ("session.welcome", "error"))
        last = frames[-1]
        assert last["t"] == "session.welcome", last
        self.welcome = last["body"]
        return self

    async def __aexit__(self, *exc: Any) -> None:
        if self.ws is not None:
            await self.ws.close()

    async def _send(self, t: str, body: dict[str, Any]) -> str:
        mid = f"e2e{next(self.ids):05d}"
        await self.ws.send_json({"v": 1, "t": t, "id": mid, "body": body})
        return mid

    async def _until(self, mid: str, terminal: tuple[str, ...], timeout: float = 25.0) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        while True:
            m = await asyncio.wait_for(self.ws.receive_json(), timeout)
            if m["t"] == "state.update":
                self.states.append(m["body"])
                continue
            out.append(m)
            if m["t"] == "nl.confirm" and self.answer:
                await self._send("nl.answer", {"prompt_id": m["body"]["prompt_id"], "choice": self.answer})
            if m.get("re") == mid and m["t"] in terminal:
                return out

    async def request(self, t: str, body: dict[str, Any]) -> list[dict[str, Any]]:
        mid = await self._send(t, body)
        term = {"kbd.open": ("kbd.state", "error"), "kbd.close": ("kbd.state", "error"),
                "kbd.set_method": ("kbd.state", "error"), "ping": ("pong",)}.get(t, ("cmd.result", "nl.result", "error"))
        return await self._until(mid, term)

    async def result(self, t: str, body: dict[str, Any]) -> dict[str, Any]:
        frames = await self.request(t, body)
        assert frames[-1]["t"] != "error", frames
        return frames[-1]["body"]

    async def key(self, key: str) -> dict[str, Any]:
        return await self.result("cmd.key", {"key": key, "action": "tap"})

    async def tool(self, tool: str, **args: Any) -> dict[str, Any]:
        return await self.result("cmd.tool", {"tool": tool, "args": args})

    async def say(self, text: str, utt: str) -> list[dict[str, Any]]:
        return await self.request("nl.request", {"utt": utt, "text": text, "source": "typed",
                                                 "locale": "en-US", "partial": False})


async def pair(stack: Stack, **body: str) -> tuple[int, dict[str, Any]]:
    async with stack.http.post(stack.hub_url + "/v1/pair", json={"device_name": "e2e phone", **body}) as r:
        return r.status, await r.json()
