"""State model (plan 4.4): one record per TV, every field with source and age; None = unknown."""
from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass
from typing import Any, Callable

from ..interfaces import TVState

log = logging.getLogger(__name__)


@dataclass
class Field:
    value: Any = None
    source: str | None = None
    evidence: str | None = None
    ts: float | None = None      # monotonic seconds

    def view(self, now: float) -> dict[str, Any]:
        d: dict[str, Any] = {"value": self.value, "source": self.source,
                             "age_ms": None if self.ts is None else int((now - self.ts) * 1000)}
        if self.evidence:
            d["evidence"] = self.evidence
        return d


class ChannelHealth:
    """Per-channel delivery counters (4.4) and demotion after delivery failures (4.6)."""

    DEMOTE_S = 10.0

    def __init__(self) -> None:
        self.ok: dict[str, int] = {}
        self.fail: dict[str, int] = {}
        self.last_error: dict[str, str] = {}
        self.down_until: dict[str, float] = {}
        self.unreliable_verifiers: set[str] = set()

    def record(self, channel: str, delivered: bool, error: str = "") -> None:
        if delivered:
            self.ok[channel] = self.ok.get(channel, 0) + 1
            self.down_until.pop(channel, None)
        else:
            self.fail[channel] = self.fail.get(channel, 0) + 1
            self.last_error[channel] = error
            self.down_until[channel] = time.monotonic() + self.DEMOTE_S

    def is_down(self, channel: str) -> bool:
        until = self.down_until.get(channel)
        return until is not None and time.monotonic() < until

    def status(self, channel: str) -> str:
        if self.is_down(channel):
            return "down"
        return "ok" if channel in self.ok else "unknown"


class StateStore:
    FIELDS = ("power", "app", "input", "audio_output", "volume", "mute")

    def __init__(self, tv_id: str, audio_output: str) -> None:
        self.tv_id = tv_id
        self.f: dict[str, Field] = {k: Field() for k in self.FIELDS}
        self._listeners: list[Callable[[], None]] = []
        self.set("audio_output", audio_output, "config")
        self.health = ChannelHealth()
        self.channels: dict[str, str] = {}
        self.running: dict[str, Any] | None = None
        self.ai = "none"     # [ai.wake] AI computer: ready|starting|off|failed|unreachable; none = not managed
        self.volume_mode = "absolute" if audio_output == "tv_speakers" else "relative"

    def on_change(self, fn: Callable[[], None]) -> None:
        self._listeners.append(fn)

    def changed(self) -> None:
        for fn in list(self._listeners):
            try:
                fn()
            except Exception:  # pragma: no cover
                log.exception("state listener failed")

    def set(self, name: str, value: Any, source: str | None, evidence: str | None = None, notify: bool = True) -> None:
        fld = self.f[name]
        changed = fld.value != value
        fld.value, fld.source, fld.evidence, fld.ts = value, source, evidence, time.monotonic()
        if changed and notify:
            self.changed()

    def get(self, name: str) -> Any:
        return self.f[name].value

    def power_strong_on(self) -> bool:
        p = self.f["power"]
        return p.value == "on" and p.evidence == "strong"

    def apply_tv_state(self, st: TVState, source: str = "tv") -> None:
        before = self.snapshot_values()
        ev = st.evidence or {}
        self.set("power", st.power, source if st.power else None, ev.get("power"), notify=False)
        if st.volume is not None or st.power != "on":
            self.set("volume", st.volume, "upnp" if st.volume is not None else None, notify=False)
        if st.muted is not None or st.power != "on":
            self.set("mute", st.muted, "upnp" if st.muted is not None else None, notify=False)
        if st.app is not None:
            self.set("app", st.app, source, notify=False)
        elif st.power != "on":
            self.set("app", None, None, notify=False)
        if st.source is not None:
            self.set("input", st.source, source, notify=False)
        if self.snapshot_values() != before:
            self.changed()

    def snapshot_values(self) -> dict[str, Any]:
        return {k: v.value for k, v in self.f.items()}

    def to_tvstate(self) -> TVState:
        ev = {k: v.evidence for k, v in self.f.items() if v.evidence}
        return TVState(power=self.get("power"), volume=self.get("volume"), muted=self.get("mute"),
                       app=self.get("app"), source=self.get("input"), evidence=ev)

    def update_body(self, reduced: bool = False) -> dict[str, Any]:
        now = time.monotonic()
        if reduced:
            return {"tv_id": self.tv_id, **{k: self.f[k].view(now) for k in ("power", "volume", "mute")}}
        body: dict[str, Any] = {"tv_id": self.tv_id}
        for k in self.FIELDS:
            body[k] = self.f[k].view(now)
        body["volume_mode"] = self.volume_mode
        body["channels"] = dict(self.channels)
        body["running"] = self.running
        body["ai"] = self.ai
        return body


class StatePoller:
    """Polls the driver every `interval_s` while sessions exist (6.2: UPnP polled every 5 s)."""

    def __init__(self, store: StateStore, driver: Any, interval_s: float, active: Callable[[], bool]) -> None:
        self.store, self.driver, self.interval_s, self.active = store, driver, interval_s, active
        self._task: asyncio.Task[None] | None = None

    async def refresh(self) -> None:
        try:
            st = await asyncio.wait_for(self.driver.get_state(), timeout=4.0)
        except Exception as e:  # unreachable is weak evidence only; keep power unknown
            log.debug("state poll failed: %s", e)
            st = TVState()
        self.store.apply_tv_state(st)
        cs = getattr(self.driver, "connection_state", None)
        if isinstance(cs, str):
            self.store.channels["samsung_ws"] = cs

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.get_running_loop().create_task(self._run())

    async def _run(self) -> None:
        while True:
            if self.active():
                await self.refresh()
            await asyncio.sleep(self.interval_s)

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except (asyncio.CancelledError, Exception):
                pass
            self._task = None
