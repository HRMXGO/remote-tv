"""AI on demand (`[ai.wake]`, docs/impl/RUNBOOK.md C): the AI computer loads the model only while
someone has the remote open, and unloads it after its own idle time.

A small always-on "AI manager" on that computer controls the model server:
    POST {url}/wake   -> {"state": "off"|"starting"|"ready"|"failed", "since": <unix s>, "detail": "..."}
                         idempotent: starts the model if it isn't running and resets the idle timer
    GET  {url}/status -> the same answer, no side effects
A manager that can't be reached (computer off or offline, timeout, error, garbled answer) is
"unreachable". The hub wakes it when a phone connects and every `keepalive_s` while one stays
connected (core/hub.py); the planner wakes it when a sentence needed the AI and no model answered.
"""
from __future__ import annotations

import asyncio
import logging
import time
from typing import Any, Callable

import aiohttp

log = logging.getLogger("remotetv.ai.wake")

STATES = ("off", "starting", "ready", "failed")
UNREACHABLE = "unreachable"

# Shown instead of planner.UNREACHABLE_MESSAGE when no model answered and the hub just asked the
# AI computer to start it. Keyed by the state that wake() returned.
_WAKING = 'The AI is waking up (a couple of minutes). Simple commands like "open netflix" work now.'
MESSAGES = {
    "off": _WAKING,
    "starting": _WAKING,
    "ready": "The AI just became ready. Please try again.",
    "failed": 'The AI couldn\'t start. Simple commands like "open netflix" still work.',
    UNREACHABLE: 'The AI computer is off or offline. Simple commands like "open netflix" still work.',
}


def wake_message(state: str) -> str:
    return MESSAGES.get(state, MESSAGES[UNREACHABLE])


class AIWaker:
    """Client for the AI manager. `wake()` and `status()` return the state, or "unreachable", and
    never raise (cancellation aside); each call takes at most `timeout_s` (or the `timeout` given).
    The last answer is kept in `state` / `detail` / `since` (manager's clock) / `checked_at` (ours,
    unix s)."""

    def __init__(self, url: str, *, keepalive_s: float = 300.0, timeout_s: float = 3.0,
                 active_window_s: float = 1800.0, on_change: Callable[[str], None] | None = None) -> None:
        self.url = url.rstrip("/")
        self.keepalive_s = keepalive_s
        self.active_window_s = active_window_s   # the hub keeps it awake this long after the last command
        self.timeout_s = timeout_s
        self.on_change = on_change          # called with the new state when it changes
        self.state = "off"                  # until the manager first answers
        self.detail = ""
        self.since: float | None = None
        self.checked_at: float | None = None
        self._session: aiohttp.ClientSession | None = None

    async def wake(self, timeout: float | None = None) -> str:
        return await self._call("POST", "/wake", timeout)

    async def status(self, timeout: float | None = None) -> str:
        return await self._call("GET", "/status", timeout)

    async def _call(self, method: str, path: str, timeout: float | None) -> str:
        try:
            if self._session is None or self._session.closed:
                self._session = aiohttp.ClientSession()
            async with asyncio.timeout(self.timeout_s if timeout is None else timeout):
                async with self._session.request(method, self.url + path) as resp:
                    if resp.status != 200:
                        raise ValueError(f"HTTP {resp.status}")
                    data: Any = await resp.json(content_type=None)
            if not isinstance(data, dict) or data.get("state") not in STATES:
                raise ValueError(f"unexpected answer {str(data)[:80]!r}")
        except Exception as e:   # timeouts, refused, DNS, HTTP errors, bad JSON: all "unreachable"
            self._record(UNREACHABLE, f"{type(e).__name__}: {e}"[:200] if str(e) else type(e).__name__)
            return UNREACHABLE
        since = data.get("since")
        self._record(data["state"], str(data.get("detail") or "")[:200],
                     float(since) if isinstance(since, (int, float)) else None)
        return self.state

    def _record(self, state: str, detail: str, since: float | None = None) -> None:
        prev = self.state
        self.state, self.detail, self.since, self.checked_at = state, detail, since, time.time()
        if state == prev:
            return
        log.info("AI manager %s: %s -> %s%s", self.url, prev, state, f" ({detail})" if detail else "")
        if self.on_change is not None:
            try:
                self.on_change(state)
            except Exception:  # pragma: no cover
                log.exception("AI state listener failed")

    async def close(self) -> None:
        if self._session is not None and not self._session.closed:
            await self._session.close()


__all__ = ["AIWaker", "MESSAGES", "STATES", "UNREACHABLE", "wake_message"]
