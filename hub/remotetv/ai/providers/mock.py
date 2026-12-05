"""Scripted provider for offline tests, the eval harness, and running the hub without a model.

`script` is either:
  - a list of replies, consumed one per model turn; or
  - a callable(user_text, turn_index, transcript) -> reply
A reply is a list of (name, args) pairs, a string (text-only reply), or an
Exception instance to raise (e.g. ProviderError(kind="timeout")).
"""
from __future__ import annotations

import asyncio
import json
import re
from typing import Any, Callable

from .base import Provider, ProviderError, ProviderReply, RawCall, Turn

Reply = Any


class ScriptedProvider(Provider):
    def __init__(self, script: list[Reply] | Callable[[str, int, list[Turn]], Reply], *,
                 name: str = "mock", local: bool = True, delay_s: float = 0.0) -> None:
        self.name = name
        self.local = local
        self.script = script
        self.delay_s = delay_s
        self.requests: list[dict[str, Any]] = []
        self._i = 0

    async def complete(self, system: str, transcript: list[Turn], *, timeout: float) -> ProviderReply:
        self.requests.append({"system": system, "transcript": list(transcript)})
        if self.delay_s:
            if self.delay_s > timeout:
                await asyncio.sleep(timeout)
                raise ProviderError(f"{self.name}: timed out", kind="timeout")
            await asyncio.sleep(self.delay_s)
        user_text = next((t["text"] for t in transcript if t["role"] == "user"), "")
        if callable(self.script):
            r = self.script(user_text, self._i, transcript)
        else:
            if self._i >= len(self.script):
                raise ProviderError(f"{self.name}: script exhausted", kind="error")
            r = self.script[self._i]
        self._i += 1
        if isinstance(r, BaseException):
            raise r
        if isinstance(r, str):
            return ProviderReply(text=r, stop_reason="end_turn")
        calls = []
        for n, (name, args) in enumerate(r):
            calls.append(RawCall(id=f"mock_{self._i}_{n}", name=name,
                                 args=None if args is None else dict(args),
                                 parse_error="invalid JSON" if args is None else None))
        return ProviderReply(calls=calls, stop_reason="tool_use")


def request_text(user_message: str) -> str:
    """Extract the utterance from a prompt.build_user_message() payload."""
    m = re.search(r"<request>\n(.*)\n</request>", user_message, re.S)
    if not m:
        return user_message
    try:
        return json.loads(m.group(1).replace("\\u003c", "<").replace("\\u003e", ">"))
    except json.JSONDecodeError:
        return m.group(1)
