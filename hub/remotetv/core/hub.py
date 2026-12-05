"""Hub assembly: config -> driver, executor, planner, router, coordinator."""
from __future__ import annotations

import asyncio
import json
import logging
import secrets
import time
from typing import Any

from .version import __version__
from . import adapters
from .config import Config
from .coordinator import Coordinator
from .power import attach as attach_power
from .router import Catalog, ChannelRouter
from .state import StatePoller, StateStore
from .text import KeyboardManager

log = logging.getLogger(__name__)


def load_or_create_identity(cfg: Config) -> dict[str, str]:
    cfg.data_dir.mkdir(parents=True, exist_ok=True)
    p = cfg.data_dir / "identity.json"
    if p.exists():
        ident = json.loads(p.read_text())
    else:
        ident = {"hub_id": cfg.hub_id or f"hub_{secrets.token_hex(3)}", "tv_id": "tv_01"}
        tmp = p.with_suffix(".tmp")
        tmp.write_text(json.dumps(ident))
        tmp.replace(p)
    if cfg.hub_id:
        ident["hub_id"] = cfg.hub_id
    return ident


class Hub:
    def __init__(self, cfg: Config, *, fake_tv: bool = False, driver: Any = None, planner: Any = "auto",
                 executor: Any = None, exec_caps: dict[str, Any] | None = None) -> None:
        self.cfg = cfg
        self.fake_tv = fake_tv
        self._driver, self._planner, self._executor, self._exec_caps = driver, planner, executor, exec_caps
        self.identity = load_or_create_identity(cfg)
        self.components: dict[str, str] = {}
        self.waker: Any = None                       # ai.wake.AIWaker when [ai.wake] is configured
        self._ai_task: asyncio.Task[None] | None = None

    async def start(self) -> None:
        cfg = self.cfg
        # Samsung token lives with the hub's other secrets (9.4) unless the config says otherwise.
        cfg.tv.setdefault("token_file", str(cfg.data_dir / "secrets" / "tv_tokens.json"))
        (cfg.data_dir / "secrets").mkdir(parents=True, exist_ok=True)
        if self._driver is None:
            self.driver, self.components["tv"] = await adapters.load_tv(cfg.tv, fake=self.fake_tv)
        else:
            self.driver, self.components["tv"] = self._driver, type(self._driver).__name__
        if self._planner == "auto":
            self.planner, self.components["planner"] = await adapters.load_planner(cfg.ai)
        else:
            self.planner, self.components["planner"] = self._planner, type(self._planner).__name__
        if self._executor is None:
            self.executor, caps, self.components["executor"] = await adapters.load_executor(cfg.executor)
        else:
            self.executor, caps, self.components["executor"] = self._executor, dict(self._exec_caps or {}), type(self._executor).__name__
            if not caps:
                raw = await self.executor.capabilities()
                caps = raw.get("caps", raw)
        self.state = StateStore(self.identity["tv_id"], cfg.profile.audio_output)
        self.state.channels = {"samsung_ws": "unknown", "samsung_rest": "unknown", "upnp": "unknown",
                               "executor": "ok" if any(caps.values()) else "absent"}
        self.catalog = Catalog(cfg)
        self.router = ChannelRouter(cfg, self.driver, self.state, self.catalog, self.executor, caps)
        attach_power(self.router)
        self.kbd = KeyboardManager(self.router)
        self.router.text = self.kbd
        self.coordinator: Coordinator
        self.poller = StatePoller(self.state, self.driver, cfg.state_poll_s, active=lambda: bool(self.coordinator.sessions))
        self.coordinator = Coordinator(self.router, self.kbd, self.state, self.catalog, self.planner, self.poller,
                                       hub_info=self.info())
        # [ai.wake]: the AI computer loads the model only while a phone has the remote open.
        self.waker = getattr(self.planner, "waker", None)
        if self.waker is not None:
            self.state.ai = self.waker.state
            self.waker.on_change = self._ai_changed
            kick = asyncio.Event()
            self._ai_used_at: float | None = None
            self.coordinator.on_session_added.append(kick.set)
            self.coordinator.on_used.append(lambda: self._ai_used(kick))
            self._ai_task = asyncio.get_running_loop().create_task(self._ai_keepalive(kick))
        # Initial connection + catalog in the background: the hub serves even when the TV is off.
        asyncio.get_running_loop().create_task(self._warm())
        self.poller.start()
        log.info("hub %s components: %s", self.identity["hub_id"], self.components)

    def _ai_changed(self, state: str) -> None:
        self.state.ai = state
        self.state.changed()          # phones see it in state.update `ai`

    AI_LOADING_POLL_S = 5.0    # while the model loads, check its status this often (phones see "ready" soon)

    def _ai_in_use(self) -> bool:
        """Some phone sent a command in the last active_window_s ([ai.wake], default 30 min)."""
        return self._ai_used_at is not None and time.monotonic() - self._ai_used_at < self.waker.active_window_s

    def _ai_used(self, kick: asyncio.Event) -> None:
        """A phone sent a command. After a quiet spell this wakes the AI right away."""
        if not self._ai_in_use() and self.coordinator.sessions:
            kick.set()
        self._ai_used_at = time.monotonic()

    async def _ai_keepalive(self, kick: asyncio.Event) -> None:
        """Keep the AI loaded while the remote is in use. `kick` wakes it right away: a phone opened
        the remote (Coordinator.add_session) or sent its first command after a quiet spell. Then,
        while a phone stays connected, every keepalive_s: wake if a phone sent a command in the
        last active_window_s, otherwise only check the status. A remote left open and unused
        therefore lets the AI computer unload the model after its own idle time; `ai` in
        state.update shows that. With nobody connected it sends nothing. wake()/status() never
        raise and are bounded by their timeout; hub.stop() cancels this task."""
        waker = self.waker
        while True:
            await kick.wait()
            while kick.is_set() or self.coordinator.sessions:
                in_use = kick.is_set() or self._ai_in_use()
                kick.clear()
                await (waker.wake() if in_use else waker.status())
                due = time.monotonic() + waker.keepalive_s
                while (left := due - time.monotonic()) > 0 and self.coordinator.sessions:
                    # while it loads, poll so phones see "ready" soon; an unused remote doesn't poll "off"
                    loading = waker.state == "starting" or (in_use and waker.state == "off")
                    try:   # a phone connecting, or using the remote after a quiet spell, wakes right away
                        await asyncio.wait_for(kick.wait(), min(left, self.AI_LOADING_POLL_S) if loading else left)
                        break
                    except asyncio.TimeoutError:
                        if loading and time.monotonic() < due:
                            await waker.status()

    TV_RETRY_S = 10.0

    async def _warm(self) -> None:
        """Connect to the TV in the background. Without a stored token this is the pairing
        (the TV shows Allow). If the TV is off or unreachable, keep trying every 10 s until it
        answers, so the prompt appears once the TV is on; a refused or missed prompt stops
        the retries until the operator types `tv` on the console (or restarts)."""
        first = True
        while True:
            ok = await self._connect_tv(announce=first)
            if first or ok:
                await self.catalog.refresh(self.driver)
                await self.poller.refresh()
            first = False
            if ok or getattr(self.driver, "paired", True):
                return      # connected, or holds a token: the driver reconnects by itself
            if getattr(self.driver, "connection_state", None) not in ("unreachable", "idle", "closed", None):
                print("\nThe TV did not allow the hub (prompt refused or missed). Type 'tv' + Enter here "
                      "to ask again, then choose Allow on the TV.\n", flush=True)
                return
            await asyncio.sleep(float(self.cfg.tv.get("pair_retry_s", self.TV_RETRY_S)))

    async def _connect_tv(self, announce: bool = True) -> bool:
        try:
            await asyncio.wait_for(self.driver.connect(), timeout=35.0)   # Allow prompt may take 30 s
            if not getattr(self, "_tv_announced", False) and getattr(self.driver, "paired", False):
                self._tv_announced = True
                print("TV connected (token stored; no Allow prompt next time).", flush=True)
            return True
        except Exception as e:
            if announce:
                log.info("TV not connected at start: %s", e)
                if not getattr(self.driver, "paired", True):
                    print("TV not reachable yet; the hub keeps trying every 10 s. Turn the TV on and "
                          "choose Allow when it asks.", flush=True)
            return False

    async def pair_tv(self) -> None:
        """Console `tv`: ask the TV for permission again (shows Allow on the TV)."""
        print("Asking the TV for permission: choose Allow on the TV (30 s).", flush=True)
        ok = await self._connect_tv(announce=False)
        st = getattr(self.driver, "connection_state", "?")
        print(f"TV connection: {'connected' if ok else st}", flush=True)
        if ok:
            await self.catalog.refresh(self.driver)
            await self.poller.refresh()

    def component_report(self) -> list[str]:
        """Human-readable lines saying which real components loaded (or which stand-ins)."""
        lines = []
        d = self.driver
        dname = type(d).__name__
        if dname == "SamsungTVDriver":
            c = d.cfg
            lines.append(f"TV driver : REAL  {dname} -> {c.host} (REST :{c.rest_port}, WSS :{c.ws_port}, "
                         f"UPnP :{c.upnp_port}; token {getattr(getattr(d, 'tokens', None), 'path', '?')})")
        else:
            lines.append(f"TV driver : STAND-IN  {dname} ({self.components.get('tv')}) - no real TV is controlled")
        ex = self.executor
        if ex is None or type(ex).__name__ == "NullExecutorClient":
            lines.append("Executor  : OFF  (network-only hub; CEC / USB keyboard / IR not available)")
        else:
            caps = sorted(k for k, v in (self.router.caps or {}).items() if v) if hasattr(self, "router") else []
            where = getattr(ex, "path", "")
            lines.append(f"Executor  : REAL  {type(ex).__name__} {where} caps={','.join(caps) or 'NONE (not reachable?)'}")
        pl = self.planner
        if pl is None:
            lines.append(f"AI planner: OFF  ({self.components.get('planner')}) - Tier 1 phrases only")
        else:
            provs = getattr(pl, "providers", None)
            if provs is not None and not provs:
                lines.append(f"AI planner: REAL  {type(pl).__name__} but NO providers configured - Tier 2 will fail closed")
            else:
                desc = ", ".join(f"{getattr(p, 'name', '?')}({type(p).__name__}"
                                 f"{' ' + str(getattr(p, 'model', '')) if getattr(p, 'model', '') else ''})"
                                 for p in (provs or []))
                lines.append(f"AI planner: REAL  {type(pl).__name__} policy={getattr(pl, 'policy', '?')} providers: {desc}")
        if self.waker is not None:
            lines.append(f"AI wake   : ON  manager {self.waker.url} - model kept loaded while the remote is in use "
                         f"(keepalive every {self.waker.keepalive_s:g} s until {self.waker.active_window_s:g} s "
                         f"after the last command)")
        return lines

    def info(self) -> dict[str, Any]:
        return {"hub_id": self.identity["hub_id"], "tv_id": self.identity["tv_id"], "hub_version": __version__}

    def caps(self) -> dict[str, Any]:
        from .keys import KEYS
        from .router import TOOLS
        return {
            "keys": sorted(set(KEYS) | {"power_on", "power_off"}),
            "tools": sorted(TOOLS - {"ask_user"}),
            "volume_mode": self.state.volume_mode,
            "text_methods": self.kbd.available(),
            "pointer": bool(getattr(self.driver, "move_pointer", None)) or self.router.has_cap("mouse"),
            "tier2": self.planner is not None and bool(getattr(self.planner, "providers", True)),
            "inputs": [{"port": i.port, "label": i.label or i.port} for i in self.cfg.inputs],
            "components": self.components,
        }

    async def stop(self) -> None:
        task, self._ai_task = self._ai_task, None
        if task is not None:
            task.cancel()
            await asyncio.wait({task}, timeout=1.0)   # an in-flight wake is just abandoned
        await self.poller.stop()
        for obj in (self.driver, self.executor, self.planner):
            close = getattr(obj, "close", None) or getattr(obj, "aclose", None)
            if close:
                try:
                    r = close()
                    if asyncio.iscoroutine(r):
                        await asyncio.wait_for(r, timeout=3.0)
                except Exception:
                    pass


__all__ = ["Hub", "load_or_create_identity"]
