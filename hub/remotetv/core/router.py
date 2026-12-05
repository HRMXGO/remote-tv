"""Channel router + dispatcher (plan 4.5, 4.6, 6.7, 6.8). Implements interfaces.Router.

Idempotency (4.6): relative actions (keys, steps, text) are sent ONCE on a channel chosen
before sending; another channel is tried only when delivery provably failed. Absolute
actions (setters, launches) may be verified and fall back.

Driver convention (see docs/impl/CONTRACT_CHANGES.md): a TVDriver result with status FAILED
means the command provably did not reach the TV unless `data["ambiguous"]` is true.
"""
from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from ..interfaces import AppInfo, Status, StepResult, ToolCall
from .config import Config, InputCfg
from .keys import KEYS, normalize_key
from .state import StateStore

log = logging.getLogger(__name__)

# 8.4: executor errors where delivery provably did not happen.
PROVABLE = {"E_PROTO", "E_BAD_ARG", "E_EXPIRED", "E_SEQ", "E_BUSY", "E_RATE", "E_UNSUPPORTED",
            "E_USB_DOWN", "E_CEC_UNCONFIGURED", "E_PRIV"}

TOOLS = {"power", "set_volume", "adjust_volume", "mute", "switch_input", "launch_app", "list_apps",
         "search_app", "type_text", "press_keys", "navigate_menu", "media_control", "set_channel",
         "run_macro", "get_state", "ask_user"}


class Cancelled(Exception):
    def __init__(self, reason: str = "user") -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass
class ExecContext:
    """Per-request context threaded through execution."""
    origin: str = "app"                      # tier0 | app | tier1 | tier2
    text: str = ""                           # the user's words (for 6.11 rule 2)
    device_id: str | None = None
    cancel: asyncio.Event = field(default_factory=asyncio.Event)
    cancel_reason: str = "user"
    confirm: Callable[[str], Awaitable[bool | None]] | None = None   # None => cannot ask
    notify: Callable[[str, dict[str, Any]], Awaitable[None]] | None = None  # push to requesting device
    hold_lane: bool = False                  # caller already holds the key lane

    def check(self) -> None:
        if self.cancel.is_set():
            raise Cancelled(self.cancel_reason)


class Catalog:
    """App catalog: driver list + config entries + aliases (entity resolver input)."""

    def __init__(self, cfg: Config) -> None:
        self.cfg = cfg
        self.apps: list[AppInfo] = [AppInfo(a.id, a.name) for a in cfg.apps]
        self.aliases: dict[str, str] = {}
        for a in cfg.apps:
            for al in a.aliases:
                self.aliases[al.lower()] = a.id
        self.loaded = False
        self._refreshing: asyncio.Future[None] | None = None

    # A real TV can take ~25 s to list apps (catalog probe at ~1.5 s per app, see tv.driver).
    REFRESH_TIMEOUT_S = 60.0

    async def refresh(self, driver: Any) -> None:
        """Single-flight: concurrent callers (startup, /v1/apps, the list_apps tool) share one
        driver listing instead of stacking requests on a TV that answers them one at a time."""
        task = self._refreshing
        if task is None or task.done():
            task = self._refreshing = asyncio.ensure_future(self._refresh(driver))
        await asyncio.shield(task)

    async def _refresh(self, driver: Any) -> None:
        t0 = time.monotonic()
        try:
            listed = await asyncio.wait_for(driver.list_apps(), timeout=self.REFRESH_TIMEOUT_S)
        except Exception as e:
            log.info("list_apps failed after %.1f s: %r", time.monotonic() - t0, e)
            listed = []
        else:
            log.info("app list: %d apps in %.1f s: %s", len(listed), time.monotonic() - t0,
                     ", ".join(a.name for a in listed))
        if listed:
            known = {a.app_id for a in self.apps}
            for a in listed:
                if a.app_id not in known:
                    self.apps.append(a)
                    known.add(a.app_id)
            self._add_catalog_aliases(known)
            self.loaded = True
        if not self.apps:
            from .fakes import DEFAULT_APPS   # well-known Samsung app ids [U]
            self.apps = list(DEFAULT_APPS)

    def _add_catalog_aliases(self, installed: set[str]) -> None:
        """Spoken aliases ("amazon", "hbo") from the Samsung catalog, for installed apps only.
        Config aliases win over catalog ones."""
        from ..tv.catalog import CATALOG
        for _, ids, aliases in CATALOG:
            app_id = next((i for i in ids if i in installed), None)
            if app_id:
                for al in aliases:
                    self.aliases.setdefault(al.lower(), app_id)

    def table(self) -> dict[str, str]:
        t = {a.name.lower(): a.app_id for a in self.apps}
        t.update({a.app_id.lower(): a.app_id for a in self.apps})
        t.update(self.aliases)
        return t

    def name(self, app_id: str) -> str:
        for a in self.apps:
            if a.app_id == app_id:
                return a.name
        return app_id

    def resolve(self, app: str) -> str | None:
        from .tier1 import resolve_name
        if not isinstance(app, str):
            return None
        return resolve_name(app, self.table())


def _res(call: ToolCall, status: Status, channel: str | None = None, detail: str = "", **data: Any) -> StepResult:
    return StepResult(call, status, channel, detail, dict(data))


class ChannelRouter:
    def __init__(self, cfg: Config, driver: Any, state: StateStore, catalog: Catalog,
                 executor: Any = None, exec_caps: dict[str, Any] | None = None) -> None:
        self.cfg = cfg
        self.p = cfg.profile
        self.driver = driver
        self.state = state
        self.catalog = catalog
        self.executor = executor
        self.caps: dict[str, Any] = exec_caps or {}
        self.lane = asyncio.Lock()          # one serial key lane per TV (4.8)
        self._last_key_t = 0.0
        self._media_playing: bool | None = None
        self.power: Any = None              # PowerSequencer, attached by the hub
        self.text: Any = None               # KeyboardManager, attached by the hub
        self.last_volume_before: int | None = None
        self._cec_claimed = False

    async def cec(self, opcode: int, params: list[int] | None = None) -> tuple[bool, bool, str, dict[str, Any]]:
        """CEC to the TV (logical address 0, never broadcast); claims an address first (5.4)."""
        if not self._cec_claimed:
            ok, _, code, _ = await self.exec_call("cec.claim", {"type": "playback", "osd_name": "RemoteTV"}, ttl_ms=5000)
            self._cec_claimed = ok
        return await self.exec_call("cec.tx", {"to": 0, "opcode": opcode, "params": params or []}, ttl_ms=5000)

    # ---- channels ----------------------------------------------------------------
    def has_cap(self, name: str) -> bool:
        return bool(self.executor) and bool(self.caps.get(name))

    def key_channels(self, logical: str) -> list[str]:
        d = KEYS[logical]
        chans: list[str] = []
        if d.samsung:
            chans.append("samsung_ws")
        if d.hid and self.has_cap(d.hid[0]):
            chans.append("hid")
        if d.ir and self.p.ir_enabled and self.has_cap("ir_tx"):
            chans.append("ir")
        return chans

    async def exec_call(self, op: str, args: dict[str, Any], ttl_ms: int = 1500) -> tuple[bool, bool, str, dict[str, Any]]:
        """Run an executor op. Returns (ok, provable_failure, error_code, result)."""
        if not self.executor:
            return False, True, "E_UNSUPPORTED", {}
        try:
            r = await asyncio.wait_for(self.executor.call(op, args, ttl_ms=ttl_ms), timeout=max(2.0, ttl_ms / 1000 + 1))
        except asyncio.TimeoutError:
            return False, False, "E_TIMEOUT", {}
        except Exception as e:
            code = getattr(e, "code", None) or getattr(e, "err", None) or "E_INTERNAL"
            return False, code in PROVABLE, str(code), {}
        if not isinstance(r, dict):
            return True, False, "", {}
        if r.get("ok") is False or r.get("err"):
            code = str(r.get("err") or "E_INTERNAL")
            delivery = r.get("delivery")
            provable = (delivery == "not_delivered") if delivery else code in PROVABLE
            return False, provable, code, r.get("r") or {}
        return True, False, "", r.get("r", r)

    async def _pace(self) -> None:
        gap = self.p.key_interval_ms / 1000
        wait = self._last_key_t + gap - time.monotonic()
        if wait > 0:
            await asyncio.sleep(wait)
        self._last_key_t = time.monotonic()

    async def key_tap(self, logical: str, *, pace: bool = True) -> StepResult:
        """Send one key tap, choosing the channel before sending (relative: sent once)."""
        call = ToolCall("key", {"key": logical})
        if logical == "play_pause":
            if self.p.play_pause_mode == "play_key":
                logical = "play"
            else:
                logical = "play" if self._media_playing is False else "pause"
                self._media_playing = logical == "play"
        if logical not in KEYS:
            return _res(call, Status.FAILED, None, f"unknown key {logical}")
        if logical in ("play", "pause"):
            self._media_playing = logical == "play"
        chans = self.key_channels(logical)
        healthy = [c for c in chans if not self.state.health.is_down(c)] or chans
        if not healthy:
            return _res(call, Status.UNSUPPORTED, None, f"no channel can send {logical}")
        d = KEYS[logical]
        last: StepResult | None = None
        for ch in healthy:
            if pace:
                await self._pace()
            if ch == "samsung_ws":
                try:
                    r = await asyncio.wait_for(self.driver.send_key(d.samsung), timeout=3.0)
                except asyncio.TimeoutError:
                    self.state.health.record(ch, False, "timeout")
                    return _res(call, Status.SENT_UNVERIFIED, ch, "no acknowledgement (not resent)")
                except Exception as e:
                    r = _res(call, Status.FAILED, ch, f"{type(e).__name__}: {e}")
                provable = (r.status == Status.FAILED and not r.data.get("ambiguous")
                            and r.data.get("delivered") is not True)
                if r.status == Status.FAILED:
                    self.state.health.record(ch, False, r.detail)
                    if provable:
                        last = _res(call, Status.FAILED, ch, r.detail)
                        continue
                    return _res(call, Status.SENT_UNVERIFIED, ch, "ambiguous delivery; not resent")
                self.state.health.record(ch, True)
                return _res(call, Status.SENT_UNVERIFIED if r.status != Status.VERIFIED else r.status, ch, r.detail)
            if ch == "hid":
                iface, usage = d.hid  # type: ignore[misc]
                ok, provable, code, _ = await self.exec_call("hid.key", {"iface": iface, "usage": usage, "mods": 0, "action": "tap"})
            else:
                ok, provable, code, _ = await self.exec_call("ir.tx", {"proto": "samsung32", "code": d.ir, "repeat": 0})
            if ok:
                self.state.health.record(ch, True)
                return _res(call, Status.SENT_UNVERIFIED, ch)
            self.state.health.record(ch, False, code)
            if not provable:
                return _res(call, Status.SENT_UNVERIFIED, ch, f"{code}; ambiguous, not resent")
            last = _res(call, Status.FAILED, ch, code)
        return last or _res(call, Status.FAILED, None, "no channel delivered")

    async def _in_lane(self, ctx: ExecContext, fn: Callable[[], Awaitable[StepResult]]) -> StepResult:
        if ctx.hold_lane:
            return await fn()
        async with self.lane:
            ctx.check()
            return await fn()

    async def keys(self, ctx: ExecContext, keys: list[str], repeat: int = 1, interval_ms: int | None = None,
                   call: ToolCall | None = None) -> StepResult:
        call = call or ToolCall("press_keys", {"keys": keys, "repeat": repeat})
        sent = 0
        last: StepResult | None = None
        for _ in range(max(1, repeat)):
            for k in keys:
                ctx.check()

                async def one(k: str = k) -> StepResult:
                    if interval_ms:
                        await asyncio.sleep(interval_ms / 1000)
                    return await self.key_tap(k)
                r = await self._in_lane(ctx, one)
                last = r
                if r.status in (Status.FAILED, Status.UNSUPPORTED):
                    return _res(call, r.status, r.channel, f"stopped after {sent} key(s): {r.detail}", sent=sent)
                if r.detail.startswith("ambiguous") or "not resent" in r.detail:
                    if sent + 1 < len(keys) * max(1, repeat):
                        return _res(call, Status.SENT_UNVERIFIED, r.channel, f"stopped after {sent + 1} key(s): {r.detail}", sent=sent + 1)
                sent += 1
        return _res(call, Status.SENT_UNVERIFIED, last.channel if last else None, "", sent=sent)

    # ---- tool dispatch -------------------------------------------------------------
    async def execute(self, call: ToolCall, ctx: ExecContext | None = None) -> StepResult:
        ctx = ctx or ExecContext()
        try:
            fn = getattr(self, f"_t_{call.name}", None)
            if fn is None:
                return _res(call, Status.UNSUPPORTED, None, f"unknown tool {call.name}")
            return await fn(call, ctx)
        except Cancelled:
            raise
        except Exception as e:
            log.exception("tool %s failed", call.name)
            return _res(call, Status.FAILED, None, f"internal error: {type(e).__name__}")

    async def _t_power(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        if self.power is None:
            return _res(call, Status.UNSUPPORTED, None, "power sequencer not configured")
        state = call.args.get("state")
        if state == "on":
            return await self.power.power_on(call, ctx)
        if state == "off":
            return await self.power.power_off(call, ctx)
        if state == "toggle":
            if self.state.power_strong_on():
                return await self.power.power_off(ToolCall("power", {"state": "off"}), ctx)
            return await self.power.power_on(ToolCall("power", {"state": "on"}), ctx)
        return _res(call, Status.FAILED, None, "state must be on or off")

    async def _read_volume(self) -> int | None:
        try:
            v = await asyncio.wait_for(self.driver.get_volume(), timeout=2.0)
        except Exception:
            v = None
        if v is not None:
            self.state.set("volume", int(v), "upnp")
            if self.p.audio_output == "tv_speakers" and self.state.volume_mode != "absolute":
                self.state.volume_mode = "absolute"
                self.state.changed()
        return v

    async def _t_set_volume(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        level = int(call.args.get("level"))
        if not 0 <= level <= 100:
            return _res(call, Status.FAILED, None, "level must be 0-100")
        if self.p.audio_output != "tv_speakers":
            return _res(call, Status.UNSUPPORTED, None,
                        "the sound system only allows volume up/down", offer="adjust_volume")
        before = self.state.get("volume")
        self.last_volume_before = before
        try:
            r = await asyncio.wait_for(self.driver.set_volume(level), timeout=3.0)
        except Exception as e:
            r = _res(call, Status.FAILED, "upnp", f"{type(e).__name__}: {e}")
        if r.status in (Status.VERIFIED, Status.SENT_UNVERIFIED):
            self.state.health.record("upnp", True)
            v = await self._read_volume()
            if v == level:
                return _res(call, Status.VERIFIED, "upnp", f"volume {level}", volume=v, before=before)
            if v is None:
                return _res(call, Status.SENT_UNVERIFIED, "upnp", f"volume set to {level}; no readback", before=before)
            self.state.health.unreliable_verifiers.add("upnp_volume")
            return _res(call, Status.SENT_UNVERIFIED, "upnp", f"asked for {level}, TV reports {v}", volume=v, before=before)
        self.state.health.record("upnp", False, r.detail)
        # Fallback: read then step (4.5). Steps are relative: sent once.
        cur = await self._read_volume()
        if cur is None:
            return _res(call, Status.UNSUPPORTED, None, "can't set an exact level on this TV; use volume up/down",
                        offer="adjust_volume")
        diff = level - cur
        if diff == 0:
            return _res(call, Status.VERIFIED, "upnp", f"volume already {level}", volume=cur)
        if abs(diff) > 50:
            return _res(call, Status.FAILED, None, "change too large to step")
        key = "volume_up" if diff > 0 else "volume_down"
        r2 = await self.keys(ctx, [key], abs(diff), call=call)
        v = await self._read_volume()
        st = Status.VERIFIED if v == level else Status.SENT_UNVERIFIED
        return _res(call, st, r2.channel, f"stepped {abs(diff)}", volume=v, before=before)

    async def _t_adjust_volume(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        delta = int(call.args.get("delta", 0))
        if delta == 0 or abs(delta) > 50:
            return _res(call, Status.FAILED, None, "delta must be 1-50 steps")
        before = self.state.get("volume")
        key = "volume_up" if delta > 0 else "volume_down"
        r = await self.keys(ctx, [key], abs(delta), call=call)
        if r.status != Status.SENT_UNVERIFIED:
            return r
        v = await self._read_volume() if self.p.audio_output == "tv_speakers" else None
        if before is not None and v is not None and v == max(0, min(100, before + delta)):
            return _res(call, Status.VERIFIED, r.channel, f"volume {v}", volume=v, before=before)
        return _res(call, Status.SENT_UNVERIFIED, r.channel, f"volume {'up' if delta > 0 else 'down'} {abs(delta)}",
                    volume=v, before=before)

    async def _t_mute(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        on = call.args.get("on")
        setter = getattr(self.driver, "set_mute", None)
        getter = getattr(self.driver, "get_mute", None)
        if on in (True, False) and setter is not None:
            try:
                r = await asyncio.wait_for(setter(bool(on)), timeout=3.0)
            except Exception as e:
                r = _res(call, Status.FAILED, "upnp", str(e))
            if r.status in (Status.VERIFIED, Status.SENT_UNVERIFIED):
                rb = None
                if getter is not None:
                    try:
                        rb = await asyncio.wait_for(getter(), timeout=2.0)
                    except Exception:
                        rb = None
                if rb is not None:
                    self.state.set("mute", bool(rb), "upnp")
                return _res(call, Status.VERIFIED if rb == on else Status.SENT_UNVERIFIED, "upnp",
                            "muted" if on else "unmuted", mute=rb)
        # No setter: toggle key. If state is known and already matches, do nothing.
        cur = self.state.get("mute")
        if on in (True, False) and cur is not None and cur == on:
            return _res(call, Status.VERIFIED, None, "already " + ("muted" if on else "unmuted"), mute=cur)
        r = await self._in_lane(ctx, lambda: self.key_tap("mute"))
        if r.status != Status.SENT_UNVERIFIED:
            return _res(call, r.status, r.channel, r.detail)
        await asyncio.sleep(0.05)
        try:
            st = await asyncio.wait_for(self.driver.get_state(), timeout=2.0)
            rb = st.muted
        except Exception:
            rb = None
        if rb is not None:
            self.state.set("mute", rb, "upnp")
            want = (not cur) if (on == "toggle" and cur is not None) else on
            if want in (True, False):
                return _res(call, Status.VERIFIED if rb == want else Status.FAILED, r.channel,
                            "muted" if rb else "unmuted", mute=rb)
            return _res(call, Status.VERIFIED, r.channel, "muted" if rb else "unmuted", mute=rb)
        return _res(call, Status.SENT_UNVERIFIED, r.channel, "toggled", toggled=True)

    def _find_input(self, source: str) -> InputCfg | None:
        from .tier1 import resolve_name
        table: dict[str, InputCfg] = {}
        for i in self.cfg.inputs:
            for name in [i.port, i.label, *i.aliases]:
                if name:
                    table[name.lower()] = i
        key = resolve_name(source, {k: k for k in table})
        if key:
            return table[key]
        s = source.replace(" ", "").upper()
        if s.startswith("HDMI") and s[4:].isdigit():
            return InputCfg(port=s, label=s, mechanism="key")
        if s in ("TV", "LIVETV", "ANTENNA", "TUNER"):
            return InputCfg(port="TV", label="TV", mechanism="key")
        return None

    async def _t_switch_input(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        src = str(call.args.get("source", ""))
        inp = self._find_input(src)
        if inp is None:
            return _res(call, Status.FAILED, None, f"unknown input {src!r}", not_found=True)
        label = inp.label or inp.port
        if inp.mechanism == "source_list":
            r = await self._in_lane(ctx, lambda: self.key_tap("source"))
            return _res(call, Status.SENT_UNVERIFIED if r.status == Status.SENT_UNVERIFIED else r.status, r.channel,
                        f"Opened the source list on the TV: pick {label} there (no direct switch proven yet)")
        port_key = inp.port.lower().replace(" ", "")
        if port_key not in KEYS:
            return _res(call, Status.UNSUPPORTED, None, f"no key for {inp.port}")
        r = await self._in_lane(ctx, lambda: self.key_tap(port_key))
        if r.status == Status.SENT_UNVERIFIED:
            self.state.set("input", inp.port, "hub_command", "weak")
            return _res(call, Status.SENT_UNVERIFIED, r.channel,
                        f"Sent {inp.port} ({label}); the hub can't see the input to confirm")
        return _res(call, r.status, r.channel, r.detail)

    async def _t_launch_app(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        app = call.args.get("app")
        app_id = self.catalog.resolve(str(app)) if app else None
        if not app_id:
            return _res(call, Status.FAILED, None, f"I don't know an app called {app!r}", not_found=True)
        name = self.catalog.name(app_id)

        content = call.args.get("content")
        meta = content if isinstance(content, str) and content else None

        async def go() -> StepResult:
            try:
                return await asyncio.wait_for(self.driver.launch_app(app_id, meta), timeout=15.0)
            except Exception as e:
                return _res(call, Status.FAILED, "samsung_rest", f"{type(e).__name__}: {e}")
        r = await self._in_lane(ctx, go)
        if r.status in (Status.VERIFIED, Status.SENT_UNVERIFIED):
            self.state.set("app", app_id, "hub_launch", "strong" if r.status == Status.VERIFIED else "weak")
            return _res(call, r.status, r.channel or "samsung_rest", f"{name} is open" if r.status == Status.VERIFIED else f"Asked the TV to open {name}", app_id=app_id)
        return _res(call, r.status, r.channel, r.detail or f"couldn't open {name}", app_id=app_id)

    async def _t_list_apps(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        if not self.catalog.loaded:
            await self.catalog.refresh(self.driver)
        return _res(call, Status.VERIFIED, None, f"{len(self.catalog.apps)} apps",
                    apps=[{"app_id": a.app_id, "name": a.name} for a in self.catalog.apps])

    async def _t_search_app(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        app = call.args.get("app")
        query = str(call.args.get("query") or "")
        r = await self._t_launch_app(ToolCall("launch_app", {"app": app}), ctx)
        if r.status not in (Status.VERIFIED, Status.SENT_UNVERIFIED):
            return _res(call, r.status, r.channel, r.detail)
        name = self.catalog.name(r.data.get("app_id", str(app)))
        if self.text is not None and ctx.notify is not None:
            await self.text.flow_open(ctx, prefill=query)
        return _res(call, Status.SENT_UNVERIFIED, r.channel,
                    f'Opened {name}. No search recipe yet: type "{query}" with the keyboard', prefill=query)

    async def _t_type_text(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        if self.text is None:
            return _res(call, Status.UNSUPPORTED, None, "text entry not configured")
        return await self.text.type_once(call, ctx)

    async def _t_press_keys(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        raw = call.args.get("keys") or []
        keys = [normalize_key(k) for k in raw]
        if not keys or any(k is None for k in keys):
            return _res(call, Status.FAILED, None, f"unknown key in {raw}")
        repeat = int(call.args.get("repeat") or 1)
        iv = call.args.get("interval_ms")
        return await self.keys(ctx, keys, repeat, int(iv) if iv else None, call=call)  # type: ignore[arg-type]

    async def _t_media_control(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        a = str(call.args.get("action", "")).lower()
        k = {"play": "play", "pause": "pause", "play_pause": "play_pause", "toggle": "play_pause", "stop": "stop",
             "rewind": "rewind", "fast_forward": "fast_forward", "ff": "fast_forward"}.get(a)
        if not k:
            return _res(call, Status.UNSUPPORTED, None, f"media action {a!r} not supported")
        r = await self._in_lane(ctx, lambda: self.key_tap(k))
        return _res(call, r.status, r.channel, r.detail or a.replace("_", " "))

    async def _t_set_channel(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        num, d = call.args.get("number"), call.args.get("direction")
        if num is not None:
            digits = list(str(int(num)))
            return await self.keys(ctx, digits + ["ok"], 1, call=call)
        if d in ("up", "down"):
            return await self.keys(ctx, [f"channel_{d}"], 1, call=call)
        return _res(call, Status.FAILED, None, "need number or direction")

    async def _t_get_state(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        body = self.state.update_body()
        parts = []
        p = body["power"]["value"]
        parts.append(f"TV is {p}" if p else "I can't tell whether the TV is on")
        app = body["app"]["value"]
        if app:
            parts.append(f"{self.catalog.name(app)} was last opened")
        v = body["volume"]["value"]
        parts.append(f"volume {v}" if v is not None else "volume unknown")
        if body["mute"]["value"]:
            parts.append("muted")
        return _res(call, Status.VERIFIED, None,
                    "I can't see the screen. " + ", ".join(parts) + ".", state=body)

    async def _t_navigate_menu(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        return _res(call, Status.UNSUPPORTED, None,
                    f"No stored path for {call.args.get('target')!r} yet (teach mode is not built yet)")

    async def _t_run_macro(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        return _res(call, Status.UNSUPPORTED, None, f"No macro named {call.args.get('name')!r}")

    async def _t_ask_user(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        return _res(call, Status.NEEDS_CONFIRMATION, None, str(call.args.get("question", "")))
