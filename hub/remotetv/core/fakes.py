"""In-process stand-ins used when another lane's component is absent (`--fake-tv`, tests).

FakeTV implements interfaces.TVDriver with a tiny Samsung model: power (on/standby),
volume 0-100, mute, foreground app, key log. WoL wakes it after `wake_delay_s`.
"""
from __future__ import annotations

import asyncio
import time
from typing import Any

from ..interfaces import AppInfo, Status, StepResult, ToolCall, TVState

DEFAULT_APPS = [
    AppInfo("3201907018807", "Netflix"),
    AppInfo("111299001912", "YouTube"),
    AppInfo("3201910019365", "Prime Video"),
    AppInfo("3201901017640", "Disney+"),
    AppInfo("3201606009684", "Spotify"),
    AppInfo("3201807016597", "Apple TV"),
    AppInfo("3201512006963", "Plex"),
]


class FakeTV:
    def __init__(self, *, power: str = "on", volume: int = 12, muted: bool = False,
                 wake_delay_s: float = 0.05, apps: list[AppInfo] | None = None,
                 upnp: bool = True, connected: bool = True, net_standby: bool = False,
                 wol_ignored: bool = False) -> None:
        self.power = power
        # Network standby: off, but REST answers PowerState "standby" and the WebSocket takes KEY_POWER.
        self.net_standby = net_standby
        # Deep standby with "Power On with Mobile" off: magic packets do nothing.
        self.wol_ignored = wol_ignored
        self.volume = volume
        self.muted = muted
        self.app: str | None = None
        self.wake_delay_s = wake_delay_s
        self.apps = list(apps or DEFAULT_APPS)
        self.upnp = upnp
        self.connected = connected
        self.keys: list[str] = []
        self.texts: list[tuple[str, bool]] = []
        self.launches: list[str] = []
        self.meta_tags: list[str | None] = []   # launch_app deep links, in order
        self.wol_count = 0
        self.fail_keys = False            # simulate socket down (provable non-delivery)
        self.key_delay_s = 0.0
        self.connection_state = "connected" if connected else "unreachable"

    # -- TVDriver -----------------------------------------------------------
    async def connect(self) -> None:
        if self.power == "on":
            self.connected = True
            self.connection_state = "connected"

    async def close(self) -> None:
        self.connected = False

    def _ok(self, ch: str, call: ToolCall, status: Status = Status.SENT_UNVERIFIED, detail: str = "",
            **data: Any) -> StepResult:
        return StepResult(call, status, ch, detail, dict(data))

    async def send_key(self, key: str, *, press: str = "Click") -> StepResult:
        call = ToolCall("key", {"key": key})
        if self.fail_keys or self.power != "on" or not self.connected:
            return StepResult(call, Status.FAILED, "samsung_ws", "socket not connected")
        if self.key_delay_s:
            await asyncio.sleep(self.key_delay_s)
        self.keys.append(key)
        if key == "KEY_VOLUP":
            self.volume = min(100, self.volume + 1)
        elif key == "KEY_VOLDOWN":
            self.volume = max(0, self.volume - 1)
        elif key == "KEY_MUTE":
            self.muted = not self.muted
        elif key == "KEY_POWER":
            self.power = "standby"
            self.connected = False
            self.connection_state = "unreachable"
        elif key == "KEY_HOME":
            self.app = None
        return self._ok("samsung_ws", call)

    async def launch_app(self, app_id: str, meta_tag: str | None = None) -> StepResult:
        call = ToolCall("launch_app", {"app": app_id})
        self.meta_tags.append(meta_tag)
        if self.power != "on":
            return StepResult(call, Status.FAILED, "samsung_rest", "TV not reachable")
        if app_id not in {a.app_id for a in self.apps}:
            return StepResult(call, Status.FAILED, "samsung_rest", "404 unknown app")
        self.app = app_id
        self.launches.append(app_id)
        return self._ok("samsung_rest", call, Status.VERIFIED, "running")

    async def list_apps(self) -> list[AppInfo]:
        return list(self.apps)

    async def send_text(self, text: str, *, submit: bool = False) -> StepResult:
        call = ToolCall("type_text", {"text": text, "submit": submit})
        if self.power != "on" or not self.connected:
            return StepResult(call, Status.FAILED, "samsung_ws", "socket not connected")
        self.texts.append((text, submit))
        return self._ok("samsung_ws", call)

    async def get_volume(self) -> int | None:
        if self.power != "on" or not self.upnp:
            return None
        return self.volume

    async def set_volume(self, level: int) -> StepResult:
        call = ToolCall("set_volume", {"level": level})
        if not self.upnp:
            return StepResult(call, Status.UNSUPPORTED, "upnp", "no UPnP")
        if self.power != "on":
            return StepResult(call, Status.FAILED, "upnp", "TV not reachable")
        self.volume = max(0, min(100, int(level)))
        return self._ok("upnp", call)

    @property
    def rest_power_state(self) -> str | None:
        """PowerState from REST, like SamsungTVDriver: None when REST doesn't answer."""
        if self.power == "on":
            return "on"
        return "standby" if self.net_standby else None

    def _wake_later(self) -> None:
        async def _wake() -> None:
            await asyncio.sleep(self.wake_delay_s)
            self.power = "on"
        asyncio.get_running_loop().create_task(_wake())

    async def power_key_if_standby(self) -> StepResult:
        call = ToolCall("key", {"key": "KEY_POWER"})
        if self.rest_power_state != "standby":
            return self._ok("samsung_ws", call, Status.UNSUPPORTED, "the TV didn't report standby", delivered=False)
        self.keys.append("KEY_POWER")
        self._wake_later()
        return self._ok("samsung_ws", call, delivered=True)

    async def get_state(self) -> TVState:
        if self.power != "on":
            if self.net_standby:
                return TVState(power="standby", evidence={"power": "strong"})
            return TVState(power=None, evidence={})
        return TVState(power="on", volume=self.volume if self.upnp else None,
                       muted=self.muted if self.upnp else None, app=self.app,
                       evidence={"power": "strong"})

    async def wake_on_lan(self) -> StepResult:
        self.wol_count += 1
        if self.power != "on" and not self.wol_ignored:
            self._wake_later()
        return StepResult(ToolCall("power", {"state": "on"}), Status.SENT_UNVERIFIED, "wol")

    # optional extras the router uses when present
    async def set_mute(self, on: bool) -> StepResult:
        call = ToolCall("mute", {"on": on})
        if not self.upnp or self.power != "on":
            return StepResult(call, Status.UNSUPPORTED, "upnp", "no UPnP")
        self.muted = bool(on)
        return self._ok("upnp", call)

    async def get_mute(self) -> bool | None:
        if self.power != "on" or not self.upnp:
            return None
        return self.muted


class FakeExecutor:
    """Minimal ExecutorClient for tests: records ops, reports caps."""

    def __init__(self, caps: dict[str, bool] | None = None, fail: dict[str, str] | None = None) -> None:
        self.caps = caps or {"kbd": True, "mouse": True, "consumer": True, "cec": True,
                             "ir_tx": False, "wol": False}
        self.fail = fail or {}
        self.calls: list[tuple[str, dict[str, Any]]] = []

    async def call(self, op: str, args: dict[str, Any], *, ttl_ms: int = 1500) -> dict[str, Any]:
        self.calls.append((op, args))
        if op in self.fail:
            return {"ok": False, "err": self.fail[op], "msg": "fake failure"}
        if op == "hid.seq":
            return {"ok": True, "r": {"sent": len(args.get("keys", []))}}
        return {"ok": True, "r": {}}

    async def capabilities(self) -> dict[str, Any]:
        return {"caps": dict(self.caps)}


class ScriptedPlanner:
    """Planner stand-in: maps exact lowercase text to a list of ToolCalls."""

    def __init__(self, script: dict[str, list[ToolCall]] | None = None, delay_s: float = 0.0,
                 error: Exception | None = None) -> None:
        self.script = script or {}
        self.delay_s = delay_s
        self.error = error
        self.seen: list[str] = []

    async def plan(self, text: str, state: TVState, apps: list[AppInfo]) -> list[ToolCall]:
        self.seen.append(text)
        if self.delay_s:
            await asyncio.sleep(self.delay_s)
        if self.error:
            raise self.error
        return list(self.script.get(text.strip().lower(), []))


def monotonic_ms() -> int:
    return int(time.monotonic() * 1000)
