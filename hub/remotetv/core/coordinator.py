"""Coordinator: sessions, request-ID replay (4.6), TTL + lane + pre-emption + holds (4.8),
NL pipeline Tier 1 -> Tier 2 -> validate -> dispatch (4.3, 6.3), prompts, statuses (4.7)."""
from __future__ import annotations

import asyncio
import itertools
import logging
import secrets
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable, Protocol

from ..interfaces import Status, StepResult, ToolCall
from . import tier1
from .clock import hub_ms
from .keys import normalize_key
from .router import Cancelled, Catalog, ChannelRouter, ExecContext
from .state import StatePoller, StateStore
from .text import KeyboardManager
from .validator import validate

log = logging.getLogger(__name__)

REPLAY_S = 60.0
CONTEXT_S = 120.0
PROMPT_S = 30.0
PLAN_TIMEOUT_S = 8.0
PARTIAL_FINAL_S = 2.0
HOLD_CREDIT_EXPIRE_S = 0.3
HOLD_STALL_S = 1.0
HOLD_MAX_S = 5.0
HOLD_MAX_VOLUP = 15
# Messages that mean someone is using the remote ([ai.wake] active_window_s). Not ping or
# tv.prewarm: apps send those on their own while the remote merely stays open.
USER_TYPES = frozenset({"cmd.key", "cmd.tool", "cmd.text", "cmd.pointer", "kbd.open", "kbd.close",
                        "kbd.set_method", "nl.request", "nl.final", "nl.cancel", "nl.answer",
                        "listen.start", "listen.stop"})


class ApiError(Exception):
    def __init__(self, code: str, msg: str, retryable: bool = False) -> None:
        super().__init__(msg)
        self.code, self.msg, self.retryable = code, msg, retryable

    def body(self) -> dict[str, Any]:
        return {"code": self.code, "msg": self.msg, "retryable": self.retryable}


class Session(Protocol):
    device_id: str
    device_name: str
    role: str

    async def send(self, t: str, body: dict[str, Any], re: str | None = None) -> None: ...


@dataclass
class CollectSession:
    """Session used by one-shot HTTPS calls: collects frames, cannot answer prompts."""
    device_id: str
    device_name: str
    role: str = "owner"
    frames: list[tuple[str, dict[str, Any]]] = field(default_factory=list)
    can_prompt: bool = False

    async def send(self, t: str, body: dict[str, Any], re: str | None = None) -> None:
        self.frames.append((t, body))


@dataclass
class Hold:
    key: str
    device_id: str
    started: float
    last_refresh: float
    credits: int = 2
    count: int = 1
    task: asyncio.Task[None] | None = None
    ended: asyncio.Event = field(default_factory=asyncio.Event)


@dataclass
class NLRun:
    device_id: str
    utt: str
    ctx: ExecContext
    prompt_id: str | None = None
    planner_task: asyncio.Task[Any] | None = None


def _status_rank(s: Status) -> int:
    return {Status.VERIFIED: 0, Status.SENT_UNVERIFIED: 1, Status.NEEDS_CONFIRMATION: 2,
            Status.UNSUPPORTED: 3, Status.CANCELLED: 4, Status.FAILED: 5}[s]


def step_json(n: int, r: StepResult) -> dict[str, Any]:
    d = {"n": n, "status": r.status.value, "channel": r.channel, "detail": r.detail}
    if r.data.get("reason"):
        d["reason"] = r.data["reason"]
    return d


def result_body(r: StepResult, timings: dict[str, int] | None = None) -> dict[str, Any]:
    body: dict[str, Any] = {"status": r.status.value, "channel": r.channel, "detail": r.detail}
    data = {k: v for k, v in r.data.items() if k not in ("reason",)}
    if data:
        body["data"] = data
    if r.status == Status.CANCELLED:
        body["reason"] = r.data.get("reason", "user")
    if timings:
        body["timings_ms"] = timings
    for k in ("typed", "of"):
        if k in r.data:
            body[k] = r.data[k]
    return body


class Coordinator:
    def __init__(self, router: ChannelRouter, kbd: KeyboardManager, state: StateStore, catalog: Catalog,
                 planner: Any = None, poller: StatePoller | None = None, hub_info: dict[str, Any] | None = None) -> None:
        self.r = router
        self.kbd = kbd
        self.state = state
        self.catalog = catalog
        self.planner = planner
        self.poller = poller
        self.hub_info = hub_info or {}
        self.sessions: set[Any] = set()
        self.on_session_added: list[Callable[[], None]] = []   # e.g. the hub waking the AI ([ai.wake])
        self.on_used: list[Callable[[], None]] = []            # a phone sent a command (USER_TYPES)
        self._done: dict[tuple[str, str], tuple[float, str, dict[str, Any]]] = {}
        self._inflight: dict[tuple[str, str], asyncio.Future[tuple[str, dict[str, Any]]]] = {}
        self.holds: dict[tuple[str, str], Hold] = {}
        self.nl_lock = asyncio.Lock()
        self.nl_active: NLRun | None = None
        self.nl_waiting = 0
        self.prompts: dict[str, tuple[asyncio.Future[str], str]] = {}
        self.partials: dict[tuple[str, str], dict[str, Any]] = {}
        self.context: dict[str, Any] | None = None   # last NL request (6.3), global per TV
        self.running_seq: NLRun | None = None
        self._prompt_ids = itertools.count(1)
        self._last_broadcast = 0.0
        self._broadcast_pending = False
        state.on_change(self._schedule_broadcast)

    # ---- sessions and state broadcast -----------------------------------------------
    def add_session(self, s: Any) -> None:
        self.sessions.add(s)
        for fn in list(self.on_session_added):
            try:
                fn()
            except Exception:  # pragma: no cover
                log.exception("session listener failed")

    def remove_session(self, s: Any) -> None:
        self.sessions.discard(s)
        for k, h in list(self.holds.items()):
            if h.device_id == s.device_id:
                self._end_hold(k)

    def _schedule_broadcast(self) -> None:
        if self._broadcast_pending:
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        self._broadcast_pending = True
        delay = max(0.0, self._last_broadcast + 0.25 - time.monotonic())
        loop.call_later(delay, lambda: loop.create_task(self._broadcast()))

    async def _broadcast(self) -> None:
        self._broadcast_pending = False
        self._last_broadcast = time.monotonic()
        body = self.state.update_body()
        for s in list(self.sessions):
            try:
                await s.send("state.update", body)
            except Exception:
                pass

    # ---- replay cache -------------------------------------------------------------
    def _gc(self) -> None:
        now = time.monotonic()
        for k, (t, *_r) in list(self._done.items()):
            if now - t > REPLAY_S:
                del self._done[k]

    async def once(self, session: Any, msg_id: str | None,
                   fn: Callable[[], Awaitable[tuple[str, dict[str, Any]]]]) -> tuple[str, dict[str, Any]]:
        """Run fn at most once per (device, id) within 60 s; replies are sent to `session`."""
        if not msg_id:
            t, body = await self._safe(fn)
            await session.send(t, body)
            return t, body
        self._gc()
        key = (session.device_id, msg_id)
        if key in self._done:
            _, t, body = self._done[key]
            await session.send(t, body, re=msg_id)
            return t, body
        if key in self._inflight:
            t, body = await asyncio.shield(self._inflight[key])
            await session.send(t, body, re=msg_id)
            return t, body
        fut: asyncio.Future[tuple[str, dict[str, Any]]] = asyncio.get_running_loop().create_future()
        self._inflight[key] = fut
        try:
            t, body = await self._safe(fn)
        finally:
            self._inflight.pop(key, None)
        if not fut.done():
            fut.set_result((t, body))
        self._done[key] = (time.monotonic(), t, body)
        await session.send(t, body, re=msg_id)
        return t, body

    async def _safe(self, fn: Callable[[], Awaitable[tuple[str, dict[str, Any]]]]) -> tuple[str, dict[str, Any]]:
        try:
            return await fn()
        except ApiError as e:
            return "error", e.body()
        except Cancelled as c:
            return "cmd.result", {"status": "cancelled", "reason": c.reason}
        except Exception as e:  # pragma: no cover - bug path
            log.exception("handler failed")
            return "error", {"code": "E_INTERNAL", "msg": f"{type(e).__name__}", "retryable": False}

    # ---- message entry point --------------------------------------------------------
    async def handle(self, session: Any, msg: dict[str, Any]) -> None:
        recv = time.monotonic()
        t = msg.get("t")
        mid = msg.get("id")
        body = msg.get("body") or {}
        if not isinstance(body, dict):
            await session.send("error", ApiError("E_BAD_REQUEST", "body must be an object").body(), re=mid)
            return
        deadline = self._deadline(msg, recv, default_ttl=1500 if t in ("cmd.key", "cmd.pointer", "cmd.text") else 5000)
        if t in USER_TYPES:
            for fn in list(self.on_used):
                fn()
        if t == "ping":
            await session.send("pong", {"hub_ms": hub_ms()}, re=mid)
        elif t == "tv.prewarm":
            asyncio.get_running_loop().create_task(self.prewarm())
        elif t == "cmd.key":
            await self._cmd_key(session, mid, body, deadline)
        elif t == "cmd.tool":
            await self.once(session, mid, lambda: self._cmd_tool(session, mid, body, deadline))
        elif t == "cmd.text":
            await self.once(session, mid, lambda: self._cmd_text(session, mid, body, deadline))
        elif t == "cmd.pointer":
            await self._cmd_pointer(session, mid, body, deadline)
        elif t in ("kbd.open", "kbd.close", "kbd.set_method"):
            await self._kbd(session, mid, t, body)
        elif t == "nl.request":
            await self._nl_request(session, mid, body, deadline)
        elif t == "nl.final":
            await self._nl_final(session, body)
        elif t == "nl.cancel":
            await self._nl_cancel(session, mid, body)
        elif t == "nl.answer":
            self._nl_answer(session, body)
        elif t in ("listen.start", "listen.stop"):
            if t == "listen.start":
                asyncio.get_running_loop().create_task(self.prewarm())
        else:
            await session.send("error", ApiError("E_BAD_REQUEST", f"unknown type {t!r}").body(), re=mid)

    def _deadline(self, msg: dict[str, Any], recv: float, default_ttl: int) -> float:
        ttl = msg.get("ttl_ms")
        ttl = int(ttl) if isinstance(ttl, (int, float)) and ttl > 0 else default_ttl
        sent = msg.get("sent_hub_ms")
        age_ms = 0
        if isinstance(sent, (int, float)):
            age_ms = max(0, hub_ms() - int(sent))
        return recv + (ttl - age_ms) / 1000

    @staticmethod
    def _check_ttl(deadline: float) -> None:
        late = time.monotonic() - deadline
        if late > 0:
            raise ApiError("E_EXPIRED", f"expired {int(late * 1000)} ms before it could run")

    async def prewarm(self) -> None:
        pre = getattr(self.r.driver, "prewarm", None)   # reconnects with a stored token; never prompts
        try:
            await asyncio.wait_for(pre() if pre else self.r.driver.connect(), timeout=5.0)
        except Exception as e:
            log.debug("prewarm connect failed: %s", e)
        if self.poller:
            await self.poller.refresh()
        self._schedule_broadcast()

    # ---- Tier 0 keys ---------------------------------------------------------------
    def preempt(self) -> None:
        run = self.running_seq
        if run is not None and run.prompt_id is None and not run.ctx.cancel.is_set():
            run.ctx.cancel_reason = "preempted"
            run.ctx.cancel.set()
            if run.planner_task and not run.planner_task.done():
                run.planner_task.cancel()

    async def _cmd_key(self, session: Any, mid: str | None, body: dict[str, Any], deadline: float) -> None:
        action = body.get("action", "tap")
        hold_id = str(body.get("hold_id") or mid or "")
        hk = (session.device_id, hold_id)
        if action == "hold":
            h = self.holds.get(hk)
            if h:
                h.credits = 2
                h.last_refresh = time.monotonic()
            return
        if action == "up":
            async def up() -> tuple[str, dict[str, Any]]:
                h = self.holds.get(hk)
                n = h.count if h else 0
                self._end_hold(hk)
                return "cmd.result", {"status": "sent_unverified", "channel": None, "data": {"repeats": max(0, n - 1), "taps": n}}
            await self.once(session, mid, up)
            return
        raw = body.get("key")
        key = normalize_key(raw) if isinstance(raw, str) else None
        if raw in ("power", "power_on", "power_off"):
            state = {"power": "toggle", "power_on": "on", "power_off": "off"}[raw]

            async def pw() -> tuple[str, dict[str, Any]]:
                self._check_ttl(deadline)
                self.preempt()
                ctx = self._ctx(session, mid, "tier0")
                r = await self.r.execute(ToolCall("power", {"state": state}), ctx)
                return "cmd.result", result_body(r)
            await self.once(session, mid, pw)
            return
        if key is None:
            await session.send("error", ApiError("E_BAD_REQUEST", f"unknown key {raw!r}").body(), re=mid)
            return
        if action not in ("tap", "down"):
            await session.send("error", ApiError("E_BAD_REQUEST", f"bad action {action!r}").body(), re=mid)
            return

        async def tap() -> tuple[str, dict[str, Any]]:
            self.preempt()
            t0 = time.monotonic()
            async with self.r.lane:
                self._check_ttl(deadline)
                t1 = time.monotonic()
                r = await self.r.key_tap(key)
            timings = {"queued": int((t1 - t0) * 1000), "emitted": int((time.monotonic() - t0) * 1000)}
            if action == "down" and r.status == Status.SENT_UNVERIFIED:
                self._start_hold(hk, key, session.device_id)
            return "cmd.result", result_body(r, timings)
        await self.once(session, mid, tap)

    def _start_hold(self, hk: tuple[str, str], key: str, device_id: str) -> None:
        self._end_hold(hk)
        now = time.monotonic()
        h = Hold(key, device_id, now, now)
        self.holds[hk] = h
        h.task = asyncio.get_running_loop().create_task(self._hold_loop(hk, h))

    def _end_hold(self, hk: tuple[str, str]) -> None:
        h = self.holds.pop(hk, None)
        if h:
            h.ended.set()
            if h.task and not h.task.done() and h.task is not asyncio.current_task():
                h.task.cancel()

    async def _hold_loop(self, hk: tuple[str, str], h: Hold) -> None:
        interval = self.r.p.hold_repeat_ms / 1000
        try:
            while True:
                await asyncio.sleep(interval)
                now = time.monotonic()
                if now - h.started > HOLD_MAX_S:
                    break
                if h.key == "volume_up" and h.count >= HOLD_MAX_VOLUP:
                    break
                since = now - h.last_refresh
                if since > HOLD_STALL_S:
                    break
                if since > HOLD_CREDIT_EXPIRE_S:
                    h.credits = 0
                if h.credits <= 0:
                    continue
                h.credits -= 1
                async with self.r.lane:
                    if h.ended.is_set():
                        break
                    r = await self.r.key_tap(h.key, pace=False)
                h.count += 1
                if r.status != Status.SENT_UNVERIFIED or "not resent" in r.detail:
                    break
        except asyncio.CancelledError:
            pass
        finally:
            if self.holds.get(hk) is h:
                self.holds.pop(hk, None)

    # ---- pointer ----------------------------------------------------------------
    async def _cmd_pointer(self, session: Any, mid: str | None, body: dict[str, Any], deadline: float) -> None:
        if body.get("click"):
            async def click() -> tuple[str, dict[str, Any]]:
                async with self.r.lane:
                    self._check_ttl(deadline)
                    r = await self.r.key_tap("ok")
                return "cmd.result", result_body(r)
            await self.once(session, mid, click)
            return
        dx, dy = body.get("dx"), body.get("dy")
        if not isinstance(dx, (int, float)) or not isinstance(dy, (int, float)):
            return
        mover = getattr(self.r.driver, "move_pointer", None)
        if mover is not None:
            try:
                await mover(int(dx), int(dy))
            except Exception:
                pass
        elif self.r.has_cap("mouse"):
            await self.r.exec_call("hid.mouse", {"dx": int(dx), "dy": int(dy), "wheel": 0, "buttons": 0}, ttl_ms=300)

    # ---- tools ------------------------------------------------------------------
    def _ctx(self, session: Any, mid: str | None, origin: str, text: str = "", utt: str | None = None) -> ExecContext:
        ctx = ExecContext(origin=origin, text=text, device_id=session.device_id)

        async def notify(t: str, body: dict[str, Any]) -> None:
            await session.send(t, body, re=mid)
        ctx.notify = notify
        if getattr(session, "can_prompt", True):
            ctx.confirm = lambda q: self._prompt(session, mid, utt, "nl.confirm", q, ["yes", "no"], ctx)
        return ctx

    async def _cmd_tool(self, session: Any, mid: str | None, body: dict[str, Any], deadline: float) -> tuple[str, dict[str, Any]]:
        name = body.get("tool")
        args = body.get("args") or {}
        if not isinstance(name, str) or not isinstance(args, dict):
            raise ApiError("E_BAD_REQUEST", "tool and args required")
        self._check_ttl(deadline)
        call = ToolCall(name, args)
        if name not in ("list_apps", "get_state"):
            v = validate([call], origin="app", text="", catalog=self.catalog,
                         current_volume=self.state.get("volume"), power=self.state.get("power"))
            if not v.ok:
                if any("unknown app" in e for e in v.errors):
                    raise ApiError("E_NOT_FOUND", "; ".join(v.errors))
                raise ApiError("E_BAD_REQUEST", "; ".join(v.errors))
            call = v.calls[0]
        ctx = self._ctx(session, mid, "app")
        self.preempt() if name in ("press_keys", "launch_app", "power", "media_control") else None
        t0 = time.monotonic()
        r = await self.r.execute(call, ctx)
        return "cmd.result", result_body(r, {"total": int((time.monotonic() - t0) * 1000)})

    # ---- keyboard ---------------------------------------------------------------
    async def _kbd(self, session: Any, mid: str | None, t: str, body: dict[str, Any]) -> None:
        if t == "kbd.open":
            s = self.kbd.open(session.device_id, trigger=str(body.get("trigger", "user")))
        elif t == "kbd.close":
            s = self.kbd.close(session.device_id)
        else:
            m = body.get("method")
            if m not in ("auto", "network_text", "hid_typing"):
                await session.send("error", ApiError("E_BAD_REQUEST", "method must be auto/network_text/hid_typing").body(), re=mid)
                return
            s = self.kbd.set_method(session.device_id, m)
        await session.send("kbd.state", self.kbd.state_body(s), re=mid)

    async def _cmd_text(self, session: Any, mid: str | None, body: dict[str, Any], deadline: float) -> tuple[str, dict[str, Any]]:
        sid = body.get("kbd_session")
        s = self.kbd.sessions.get(sid) if isinstance(sid, str) else None
        if s is None:
            s = self.kbd.latest_for(session.device_id) or self.kbd.open(session.device_id)
        text = body.get("text")
        rev = body.get("rev", s.last_rev + 1)
        if not isinstance(text, str) or not isinstance(rev, int):
            raise ApiError("E_BAD_REQUEST", "text (string) and rev (int) required")
        s.secret = bool(body.get("secret"))
        ctx = self._ctx(session, mid, "tier0")
        r = await self.kbd.apply_revision(s, rev, text, bool(body.get("submit")), bool(body.get("clear_first")), ctx)
        out = result_body(r)
        out.setdefault("typed", r.data.get("typed", 0))
        out.setdefault("of", len(text))
        out["kbd_session"] = s.id
        if s.secret:
            out.pop("data", None)
        return "cmd.result", out

    # ---- prompts ----------------------------------------------------------------
    async def _prompt(self, session: Any, mid: str | None, utt: str | None, kind: str, text: str,
                      options: list[str], ctx: ExecContext) -> bool:
        pid = f"p_{next(self._prompt_ids)}_{secrets.token_hex(2)}"
        fut: asyncio.Future[str] = asyncio.get_running_loop().create_future()
        self.prompts[pid] = (fut, session.device_id)
        run = self.running_seq
        if run is not None:
            run.prompt_id = pid
        body = {"prompt_id": pid, "text": text, "options": options, "expires_ms": int(PROMPT_S * 1000)}
        if utt:
            body["utt"] = utt
        else:
            body["re"] = mid
        try:
            await session.send(kind, body, re=mid)
            cancel_wait = asyncio.ensure_future(ctx.cancel.wait())
            done, _ = await asyncio.wait({fut, cancel_wait}, timeout=PROMPT_S, return_when=asyncio.FIRST_COMPLETED)
            cancel_wait.cancel()
            if fut in done:
                choice = fut.result()
                if kind == "nl.ask":
                    ctx.__dict__["answer"] = choice
                    return True
                return str(choice).lower() in ("yes", "y", "ok", "confirm", "true", "1")
            if ctx.cancel.is_set():
                raise Cancelled(ctx.cancel_reason)
            raise Cancelled("prompt_timeout")
        finally:
            self.prompts.pop(pid, None)
            if run is not None and run.prompt_id == pid:
                run.prompt_id = None

    def _nl_answer(self, session: Any, body: dict[str, Any]) -> None:
        pid = body.get("prompt_id")
        entry = self.prompts.get(pid) if isinstance(pid, str) else None
        if entry and not entry[0].done():
            entry[0].set_result(str(body.get("choice", "")))

    # ---- natural language -------------------------------------------------------
    async def _nl_request(self, session: Any, mid: str | None, body: dict[str, Any], deadline: float) -> None:
        text = body.get("text")
        utt = str(body.get("utt") or mid or "")
        if not isinstance(text, str):
            await session.send("error", ApiError("E_BAD_REQUEST", "text required").body(), re=mid)
            return
        key = (session.device_id, utt)
        if body.get("partial"):
            p = self.partials.get(key)
            if p is None:
                p = {"mid": mid, "text": text, "body": body, "session": session, "deadline": deadline}
                self.partials[key] = p
            p["text"] = text
            p["mid"] = mid or p["mid"]
            if p.get("timer"):
                p["timer"].cancel()
            loop = asyncio.get_running_loop()
            p["timer"] = loop.call_later(PARTIAL_FINAL_S, lambda: loop.create_task(self._flush_partial(key)))
            return
        self.partials.pop(key, None)
        await self.once(session, mid, lambda: self.run_nl(session, mid, utt, text, str(body.get("source", "typed"))))

    async def _flush_partial(self, key: tuple[str, str], final_text: str | None = None) -> None:
        p = self.partials.pop(key, None)
        if not p:
            return
        if p.get("timer"):
            p["timer"].cancel()
        text = final_text if final_text is not None else p["text"]
        await self.once(p["session"], p["mid"], lambda: self.run_nl(p["session"], p["mid"], key[1], text, "speech"))

    async def _nl_final(self, session: Any, body: dict[str, Any]) -> None:
        utt = str(body.get("utt") or "")
        text = body.get("text")
        key = (session.device_id, utt)
        if key in self.partials and isinstance(text, str):
            await self._flush_partial(key, text)

    async def _nl_cancel(self, session: Any, mid: str | None, body: dict[str, Any]) -> None:
        utt = body.get("utt")
        run = self.nl_active
        if run and (utt is None or run.utt == utt):
            run.ctx.cancel_reason = "user"
            run.ctx.cancel.set()
            if run.planner_task:
                run.planner_task.cancel()
            return  # the running request answers with nl.result cancelled
        p = self.partials.pop((session.device_id, str(utt)), None)
        if p and p.get("timer"):
            p["timer"].cancel()
        await session.send("nl.result", {"utt": utt, "status": "cancelled", "reason": "user", "steps": []}, re=mid)

    def _tier1_ctx(self) -> tier1.Tier1Context:
        names = {a.app_id: a.name for a in self.catalog.apps}
        inputs: dict[str, str] = {}
        for i in self.r.cfg.inputs:
            for n in [i.port, i.label, *i.aliases]:
                if n:
                    inputs[n.lower()] = i.port
        return tier1.Tier1Context(apps=self.catalog.table(), app_names=names, inputs=inputs)

    async def run_nl(self, session: Any, mid: str | None, utt: str, text: str, source: str) -> tuple[str, dict[str, Any]]:
        # Admission (4.8): one runs, one may wait; a new request from the same phone replaces its waiting prompt.
        act = self.nl_active
        if act is not None:
            if act.device_id == session.device_id and act.prompt_id is not None:
                act.ctx.cancel_reason = "superseded"
                act.ctx.cancel.set()
            elif self.nl_waiting >= 1:
                raise ApiError("E_BUSY", "Still working on the last request", True)
        self.nl_waiting += 1
        try:
            await self.nl_lock.acquire()
        finally:
            self.nl_waiting -= 1
        try:
            ctx = self._ctx(session, mid, "tier1", text=text, utt=utt)
            run = NLRun(session.device_id, utt, ctx)
            self.nl_active = run
            self.running_seq = run
            return "nl.result", await self._nl_pipeline(session, mid, utt, text, run)
        finally:
            self.nl_active = None
            self.running_seq = None
            if self.state.running is not None:
                self.state.running = None
                self.state.changed()
            self.nl_lock.release()

    async def _nl_pipeline(self, session: Any, mid: str | None, utt: str, text: str, run: NLRun,
                           depth: int = 0) -> dict[str, Any]:
        t0 = time.monotonic()
        ctx = run.ctx
        timings: dict[str, int] = {}

        def done(status: Status | str, msg: str, steps: list[dict[str, Any]] | None = None, **extra: Any) -> dict[str, Any]:
            timings["total"] = int((time.monotonic() - t0) * 1000)
            b = {"utt": utt, "status": status.value if isinstance(status, Status) else status, "text": msg,
                 "steps": steps or [], "timings_ms": timings}
            b.update({k: v for k, v in extra.items() if v is not None})
            return b

        m = tier1.match(text, self._tier1_ctx())
        timings["route"] = int((time.monotonic() - t0) * 1000)
        tier = 1
        calls: list[ToolCall]
        understood: str
        if m is not None and m.kind == "again":
            c = self._recent_context()
            if not c:
                return done(Status.FAILED, "There's nothing recent to repeat")
            calls, understood = list(c["calls"]), "Again: " + c["understood"]
        elif m is not None and m.kind == "undo":
            c = self._recent_context()
            if not c or not c.get("undo"):
                return done(Status.UNSUPPORTED, "I can't undo the last action")
            calls, understood = list(c["undo"]["calls"]), c["undo"]["understood"]
        elif m is not None:
            calls, understood = m.calls, m.understood
        else:
            tier = 2
            ctx.origin = "tier2"
            if self.planner is None:
                await session.send("nl.route", {"utt": utt, "tier": 2, "understood": "(no AI model configured)"}, re=mid)
                return done(Status.FAILED, "I couldn't turn that into a safe action (no AI model is configured)",
                            error="E_PROVIDER")
            await session.send("nl.route", {"utt": utt, "tier": 2, "understood": "Thinking…"}, re=mid)
            tp = time.monotonic()
            run.planner_task = asyncio.ensure_future(
                self.planner.plan(text, self.state.to_tvstate(), list(self.catalog.apps)))
            try:
                calls = await asyncio.wait_for(asyncio.shield(run.planner_task), timeout=PLAN_TIMEOUT_S)
            except asyncio.CancelledError:
                if ctx.cancel.is_set():
                    return done(Status.CANCELLED, "Cancelled", reason=ctx.cancel_reason)
                raise
            except asyncio.TimeoutError:
                run.planner_task.cancel()
                return done(Status.FAILED, "The AI model took too long. Try again or rephrase", error="E_PROVIDER")
            except Exception as e:
                log.warning("planner failed: %s", e)
                if ctx.cancel.is_set():
                    return done(Status.CANCELLED, "Cancelled", reason=ctx.cancel_reason)
                st = getattr(e, "status", None)
                if st in (Status.CANCELLED, "cancelled"):
                    return done(Status.CANCELLED, str(e) or "Cancelled", reason="user")
                if st is not None:   # remotetv.ai.PlanningError: its message is user-facing
                    return done(Status.FAILED, str(e) or "I couldn't turn that into a safe action")
                return done(Status.FAILED, "I couldn't turn that into a safe action", error="E_PROVIDER")
            finally:
                timings["plan"] = int((time.monotonic() - tp) * 1000)
            if ctx.cancel.is_set():
                return done(Status.CANCELLED, "Cancelled", reason=ctx.cancel_reason)
            calls = list(calls or [])
            understood = "; ".join(self._summ(c) for c in calls) or "(nothing)"

        confirmed = False
        # AI risk policy confirmation (ai lane): ask_user carrying `confirmation`; show as nl.confirm.
        if (len(calls) == 1 and calls[0].name == "ask_user" and isinstance(calls[0].args.get("confirmation"), dict)
                and hasattr(self.planner, "confirm")):
            conf = calls[0].args["confirmation"]
            q = str(calls[0].args.get("question") or "Go ahead?")
            if ctx.confirm is None:
                return done(Status.NEEDS_CONFIRMATION, q)
            await session.send("nl.route", {"utt": utt, "tier": tier, "understood": q}, re=mid)
            try:
                ok = await ctx.confirm(q)
            except Cancelled as c:
                getattr(self.planner, "cancel", lambda _i: None)(conf.get("id"))
                return done(Status.CANCELLED, "No answer; cancelled" if c.reason == "prompt_timeout" else "Cancelled", reason=c.reason)
            if not ok:
                getattr(self.planner, "cancel", lambda _i: None)(conf.get("id"))
                return done(Status.CANCELLED, "Cancelled. Nothing was changed.", reason="user")
            calls = list(self.planner.confirm(conf.get("id")) or [])
            if not calls:
                return done(Status.FAILED, "That confirmation expired; please ask again")
            confirmed = True
            understood = "; ".join(self._summ(c) for c in calls)
        # ask_user from the model: one question, then re-plan with the answer.
        if len(calls) == 1 and calls[0].name == "ask_user":
            q = str(calls[0].args.get("question", ""))
            opts = [str(o) for o in (calls[0].args.get("options") or [])][:6]
            if depth > 0 or ctx.confirm is None:
                return done(Status.NEEDS_CONFIRMATION, q, question=q, options=opts)
            try:
                await self._prompt(session, mid, utt, "nl.ask", q, opts, ctx)
            except Cancelled as c:
                return done(Status.CANCELLED, "No answer" if c.reason == "prompt_timeout" else "Cancelled", reason=c.reason)
            answer = ctx.__dict__.get("answer", "")
            return await self._nl_pipeline(session, mid, utt, f"{text} — {answer}" if tier == 2 else answer, run, depth + 1)

        v = validate(calls, origin=ctx.origin, text=text, catalog=self.catalog,
                     current_volume=self.state.get("volume"), power=self.state.get("power"))
        if not v.ok:
            log.info("plan rejected: %s", v.errors)
            await session.send("nl.route", {"utt": utt, "tier": tier, "understood": understood}, re=mid)
            msg = "I couldn't turn that into a safe action"
            if tier == 1 and any("unknown app" in e for e in v.errors):
                msg = "I don't know that app"
            return done(Status.FAILED, msg, errors=v.errors)
        calls = v.calls
        if tier == 2:
            understood = "; ".join(self._summ(c) for c in calls)
        await session.send("nl.route", {"utt": utt, "tier": tier, "understood": understood}, re=mid)
        await session.send("nl.plan", {"utt": utt, "steps": [{"n": i + 1, "summary": self._summ(c)} for i, c in enumerate(calls)]}, re=mid)
        if v.confirm and not confirmed:
            self.running_seq = run
            if ctx.confirm is None:
                return done(Status.NEEDS_CONFIRMATION, " ".join(v.confirm))
            try:
                ok = await ctx.confirm(" ".join(v.confirm))
            except Cancelled as c:
                return done(Status.CANCELLED, "Cancelled" if c.reason != "prompt_timeout" else "No answer; cancelled", reason=c.reason)
            if not ok:
                return done(Status.CANCELLED, "Cancelled", reason="user")

        # Dispatch (6.12): stop at the first failure or ambiguous relative step.
        self.running_seq = run
        steps: list[dict[str, Any]] = []
        results: list[StepResult] = []
        before_volume = self.state.get("volume")
        before_mute = self.state.get("mute")
        for i, c in enumerate(calls, 1):
            try:
                ctx.check()
                self.state.running = {"request_id": mid, "device_name": session.device_name, "step": i}
                self.state.changed()
                r = await self.r.execute(c, ctx)
            except Cancelled as cx:
                steps.append({"n": i, "status": "cancelled", "channel": None, "reason": cx.reason})
                await session.send("nl.progress", {"utt": utt, "n": i, "status": "cancelled"}, re=mid)
                return done(Status.CANCELLED, f"Stopped at step {i}" + (" (another button was pressed)" if cx.reason == "preempted" else ""),
                            steps, reason=cx.reason, warning="The TV may be mid-menu" if i > 1 else None)
            results.append(r)
            steps.append(step_json(i, r))
            await session.send("nl.progress", {"utt": utt, "n": i, "status": r.status.value}, re=mid)
            if r.status in (Status.FAILED, Status.UNSUPPORTED, Status.NEEDS_CONFIRMATION, Status.CANCELLED):
                break
            if i < len(calls) and ("not resent" in r.detail or r.data.get("ambiguous")):
                break
        final = max((r.status for r in results), key=_status_rank) if results else Status.FAILED
        if len(results) < len(calls) and final in (Status.VERIFIED, Status.SENT_UNVERIFIED):
            final = Status.SENT_UNVERIFIED
        last = results[-1]
        msg = last.detail or understood
        if len(calls) > 1:
            msg = f"{understood}: " + ("done" if final == Status.VERIFIED else last.detail or final.value)
        extra: dict[str, Any] = {}
        if final == Status.CANCELLED:
            extra["reason"] = last.data.get("reason", "user")
        undo = self._inverse(calls, results, before_volume, before_mute)
        if undo:
            extra["undo"] = {"text": "undo", "understood": undo["understood"]}
        if any(r.data.get("toggled") for r in results):
            extra["toggled"] = True
        if final in (Status.VERIFIED, Status.SENT_UNVERIFIED):
            self.context = {"ts": time.monotonic(), "calls": calls, "understood": understood, "undo": undo}
            if tier == 1 and hasattr(self.planner, "remember"):
                try:
                    self.planner.remember(text, calls)
                except Exception:
                    pass
        if len(results) == 1 and results[0].data.get("state"):
            extra["state"] = results[0].data["state"]
        return done(final, msg, steps, **extra)

    def _recent_context(self) -> dict[str, Any] | None:
        c = self.context
        if c and time.monotonic() - c["ts"] <= CONTEXT_S:
            return c
        return None

    def _inverse(self, calls: list[ToolCall], results: list[StepResult], vol: int | None, mute: bool | None) -> dict[str, Any] | None:
        if len(calls) != 1 or not results or results[0].status not in (Status.VERIFIED, Status.SENT_UNVERIFIED):
            return None
        c = calls[0]
        if c.name == "adjust_volume":
            d = -int(c.args["delta"])
            return {"calls": [ToolCall("adjust_volume", {"delta": d})], "understood": f"Volume {'up' if d > 0 else 'down'} {abs(d)}"}
        if c.name == "set_volume":
            before = results[0].data.get("before", vol)
            if before is not None:
                return {"calls": [ToolCall("set_volume", {"level": int(before)})], "understood": f"Set volume back to {before}"}
        if c.name == "mute":
            if c.args.get("on") in (True, False):
                return {"calls": [ToolCall("mute", {"on": not c.args["on"]})], "understood": "Unmute" if c.args["on"] else "Mute"}
            return {"calls": [ToolCall("mute", {"on": "toggle"})], "understood": "Toggle mute back"}
        if c.name == "press_keys" and c.args.get("keys") == ["back"] and c.args.get("repeat", 1) == 1:
            return None   # no safe inverse for Back
        return None

    def _summ(self, c: ToolCall) -> str:
        a = c.args
        n = c.name
        if n == "power":
            return f"Turn the TV {a.get('state')}"
        if n == "set_volume":
            return f"Set volume to {a.get('level')}"
        if n == "adjust_volume":
            d = int(a.get("delta", 0))
            return f"Volume {'up' if d > 0 else 'down'} {abs(d)}"
        if n == "mute":
            return {True: "Mute", False: "Unmute"}.get(a.get("on"), "Toggle mute")
        if n in ("launch_app", "search_app"):
            name = self.catalog.name(str(a.get("app")))
            return f"Open {name}" if n == "launch_app" else f'Search {name} for "{a.get("query")}"'
        if n == "switch_input":
            return f"Switch to {a.get('source')}"
        if n == "type_text":
            return f'Type "{a.get("text")}"'
        if n == "press_keys":
            r = a.get("repeat") or 1
            return "Press " + ", ".join(map(str, a.get("keys") or [])) + (f" ×{r}" if r != 1 else "")
        if n == "media_control":
            return str(a.get("action", "")).replace("_", " ").capitalize()
        if n == "set_channel":
            return f"Channel {a.get('number') if a.get('number') is not None else a.get('direction')}"
        if n == "get_state":
            return "Report the TV's state"
        return n.replace("_", " ").capitalize()

    # ---- one-shot HTTPS helpers --------------------------------------------------
    async def oneshot(self, device_id: str, device_name: str, body: dict[str, Any]) -> dict[str, Any]:
        sess = CollectSession(device_id, device_name)
        mid = body.get("id")
        if not isinstance(mid, str) or not mid:
            raise ApiError("E_BAD_REQUEST", "id required")
        kind = body.get("kind")
        deadline = time.monotonic() + 5.0
        if kind == "text":
            text = body.get("text")
            if not isinstance(text, str):
                raise ApiError("E_BAD_REQUEST", "text required")
            coro = self.once(sess, mid, lambda: self.run_nl(sess, mid, mid, text, "typed"))
        elif kind == "key":
            coro = self._cmd_key(sess, mid, {"key": body.get("key"), "action": "tap"}, deadline)
        elif kind == "tool":
            coro = self.once(sess, mid, lambda: self._cmd_tool(sess, mid, {"tool": body.get("tool"), "args": body.get("args") or {}}, deadline))
        else:
            raise ApiError("E_BAD_REQUEST", "kind must be text, key or tool")
        task = asyncio.ensure_future(coro)
        try:
            await asyncio.wait_for(asyncio.shield(task), timeout=5.0)
        except asyncio.TimeoutError:
            return {"status": "sent_unverified", "detail": "still running", "running": True}
        for t, b in reversed(sess.frames):
            if t in ("cmd.result", "nl.result"):
                return b
            if t == "error":
                raise ApiError(b.get("code", "E_INTERNAL"), b.get("msg", ""), bool(b.get("retryable")))
        raise ApiError("E_INTERNAL", "no result")

    async def quick(self, device_id: str, action: str) -> dict[str, Any]:
        sess = CollectSession(device_id, "quick")
        if action == "mute_toggle":
            r = await self.r.execute(ToolCall("mute", {"on": "toggle"}), self._ctx(sess, None, "tier0"))
        elif action in ("play_pause", "pause", "play", "volume_up", "volume_down"):
            self.preempt()
            async with self.r.lane:
                r = await self.r.key_tap(action)
        else:
            raise ApiError("E_BAD_REQUEST", f"unknown quick action {action!r}")
        return {"status": r.status.value, "state": {"mute": self.state.get("mute"), "volume": self.state.get("volume")}}
