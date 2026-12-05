"""Shared contracts between implementation lanes. Owned by the coordinator.

Lanes implement these Protocols; they must not change signatures here without
telling the coordinator (write a note in docs/impl/CONTRACT_CHANGES.md).
Wire formats follow docs/plans/fable/remote_tv_20261204_203730_v4.md:
  8.1 Samsung reference, 8.2 hub API, 8.3 tool schema, 8.4 executor protocol.
Python target: 3.11 (Raspberry Pi OS Bookworm). Async everywhere (asyncio).
"""
from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Protocol


class Status(str, Enum):
    """Result statuses (plan 4.7). Every step and request ends with exactly one."""
    VERIFIED = "verified"
    SENT_UNVERIFIED = "sent_unverified"
    FAILED = "failed"
    UNSUPPORTED = "unsupported"
    NEEDS_CONFIRMATION = "needs_confirmation"
    CANCELLED = "cancelled"


@dataclass
class ToolCall:
    """One call from the closed tool set (plan 8.3)."""
    name: str                       # e.g. "power", "set_volume", "launch_app"
    args: dict[str, Any] = field(default_factory=dict)


@dataclass
class StepResult:
    tool: ToolCall
    status: Status
    channel: str | None = None      # "samsung_ws", "samsung_rest", "upnp", "cec", "hid", "ir", "wol"
    detail: str = ""
    data: dict[str, Any] = field(default_factory=dict)


@dataclass
class TVState:
    """Plan 4.4. Unknown fields are None. `evidence` maps field -> 'strong'|'weak'."""
    power: str | None = None        # "on" | "off" | "standby" | "art" | None
    volume: int | None = None
    muted: bool | None = None
    app: str | None = None          # foreground app id if known
    source: str | None = None
    evidence: dict[str, str] = field(default_factory=dict)


@dataclass
class AppInfo:
    app_id: str
    name: str


class TVDriver(Protocol):
    """Samsung network drivers (lane: tv). Talks WSS :8002, REST :8001, UPnP, WoL."""
    async def connect(self) -> None: ...
    async def close(self) -> None: ...
    async def send_key(self, key: str, *, press: str = "Click") -> StepResult: ...   # "KEY_VOLUP" etc.
    async def launch_app(self, app_id: str, meta_tag: str | None = None) -> StepResult: ...
    async def list_apps(self) -> list[AppInfo]: ...
    async def send_text(self, text: str, *, submit: bool = False) -> StepResult: ...
    async def get_volume(self) -> int | None: ...
    async def set_volume(self, level: int) -> StepResult: ...
    async def get_state(self) -> TVState: ...
    async def wake_on_lan(self) -> StepResult: ...


class ExecutorClient(Protocol):
    """Brain-side client of the executor (lane: executor). Frames per plan 8.4."""
    async def call(self, op: str, args: dict[str, Any], *, ttl_ms: int = 1500) -> dict[str, Any]: ...
    async def capabilities(self) -> dict[str, Any]: ...


class Planner(Protocol):
    """AI layer (lane: ai). Text + state -> tool calls. Tier 1 fast path lives in core."""
    async def plan(self, text: str, state: TVState, apps: list[AppInfo]) -> list[ToolCall]: ...


class Router(Protocol):
    """Core (lane: brain). Executes tool calls over the best channel (plan 4.5, 4.6)."""
    async def execute(self, call: ToolCall) -> StepResult: ...
