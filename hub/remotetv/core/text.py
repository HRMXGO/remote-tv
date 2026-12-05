"""Keyboard sessions and text entry (plan 6.9).

network_text: whole string via the TV driver's send_text (SendInputString) on each revision.
hid_typing:  longest-common-prefix diff -> Backspaces + typed rest, via executor hid.seq
             batches of <= 64 keys, US layout table held in the brain.
"""
from __future__ import annotations

import itertools
import logging
from dataclasses import dataclass, field
from typing import Any

from ..interfaces import Status, StepResult, ToolCall
from .router import ChannelRouter, ExecContext

log = logging.getLogger(__name__)

SHIFT = 0x02
BACKSPACE = (0, 42)
ENTER = (0, 40)
MAX_LEN = 256


def _build_us_layout() -> dict[str, tuple[int, int]]:
    t: dict[str, tuple[int, int]] = {}
    for i, c in enumerate("abcdefghijklmnopqrstuvwxyz"):
        t[c] = (0, 4 + i)
        t[c.upper()] = (SHIFT, 4 + i)
    for i, c in enumerate("1234567890"):
        t[c] = (0, 30 + i)
    for i, c in enumerate("!@#$%^&*()"):
        t[c] = (SHIFT, 30 + i)
    plain = {" ": 44, "-": 45, "=": 46, "[": 47, "]": 48, "\\": 49, ";": 51, "'": 52, "`": 53, ",": 54, ".": 55, "/": 56}
    shifted = {"_": 45, "+": 46, "{": 47, "}": 48, "|": 49, ":": 51, '"': 52, "~": 53, "<": 54, ">": 55, "?": 56}
    t.update({c: (0, u) for c, u in plain.items()})
    t.update({c: (SHIFT, u) for c, u in shifted.items()})
    return t


US_LAYOUT = _build_us_layout()
US_CHARSET = "".join(sorted(US_LAYOUT))


@dataclass
class KbdSession:
    id: str
    device_id: str | None
    method: str
    reason: str
    trigger: str = "user"
    open: bool = True
    last_rev: int = -1
    typed: str = ""                      # what the hub believes is in the TV field (hid_typing)
    override: str | None = None
    secret: bool = False
    extra: dict[str, Any] = field(default_factory=dict)


class KeyboardManager:
    def __init__(self, router: ChannelRouter) -> None:
        self.r = router
        self.sessions: dict[str, KbdSession] = {}
        self._ids = itertools.count(1)
        self.forced: str | None = router.cfg.tv.get("text_method")   # optional config override

    def available(self) -> list[str]:
        m = ["network_text"]
        if self.r.has_cap("kbd"):
            m.append("hid_typing")
        return m

    def choose(self) -> tuple[str, str]:
        if self.forced in ("network_text", "hid_typing"):
            return self.forced, "set in the hub config"
        if self.r.has_cap("kbd"):
            return "hid_typing", "USB keyboard reaches any focused field"
        return "network_text", "no USB keyboard on this hub; uses the TV's on-screen keyboard"

    def state_body(self, s: KbdSession) -> dict[str, Any]:
        cons = {"charset": US_CHARSET if s.method == "hid_typing" else "any", "max_len": MAX_LEN}
        body = {"open": s.open, "trigger": s.trigger, "method": s.method, "reason": s.reason,
                "constraints": cons, "kbd_session": s.id}
        body.update(s.extra)
        return body

    def open(self, device_id: str | None, trigger: str = "user", prefill: str | None = None) -> KbdSession:
        method, reason = self.choose()
        s = KbdSession(f"k{next(self._ids)}", device_id, method, reason, trigger)
        if prefill is not None:
            s.extra["prefill"] = prefill
        self.sessions[s.id] = s
        # Bound memory: keep the last 20 sessions.
        for old in list(self.sessions)[:-20]:
            self.sessions.pop(old, None)
        return s

    def latest_for(self, device_id: str | None) -> KbdSession | None:
        for s in reversed(list(self.sessions.values())):
            if s.device_id == device_id and s.open:
                return s
        return None

    def close(self, device_id: str | None) -> KbdSession:
        s = self.latest_for(device_id) or KbdSession("k0", device_id, *self.choose())
        s.open = False
        return s

    def set_method(self, device_id: str | None, method: str) -> KbdSession:
        s = self.latest_for(device_id) or self.open(device_id)
        if method == "auto":
            s.method, s.reason = self.choose()
            s.override = None
        elif method in self.available():
            s.method, s.reason, s.override = method, "chosen on the phone", method
        else:
            s.reason = f"{method} is not available on this hub"
        s.typed = ""
        return s

    async def flow_open(self, ctx: ExecContext, prefill: str | None = None) -> None:
        s = self.open(ctx.device_id, trigger="flow", prefill=prefill)
        if ctx.notify:
            await ctx.notify("kbd.state", self.state_body(s))

    # ---- sending -----------------------------------------------------------------
    async def apply_revision(self, s: KbdSession, rev: int, text: str, submit: bool, clear_first: bool,
                             ctx: ExecContext) -> StepResult:
        call = ToolCall("type_text", {"text": "<secret>" if s.secret else text, "submit": submit})
        if rev <= s.last_rev:
            return StepResult(call, Status.CANCELLED, None, "superseded", {"reason": "superseded"})
        s.last_rev = rev
        if len(text) > MAX_LEN:
            return StepResult(call, Status.FAILED, None, f"text longer than {MAX_LEN}")
        if s.method == "hid_typing":
            return await self._hid(s, text, submit, clear_first, ctx, call)
        return await self._network(text, submit, ctx, call)

    async def _network(self, text: str, submit: bool, ctx: ExecContext, call: ToolCall) -> StepResult:
        async def go() -> StepResult:
            try:
                return await self.r.driver.send_text(text, submit=submit)
            except Exception as e:
                return StepResult(call, Status.FAILED, "samsung_ws", f"{type(e).__name__}: {e}")
        r = await self.r._in_lane(ctx, go)
        st = r.status if r.status != Status.VERIFIED else Status.VERIFIED
        return StepResult(call, st, r.channel or "samsung_ws", r.detail,
                          {"typed": len(text) if st in (Status.VERIFIED, Status.SENT_UNVERIFIED) else 0, "of": len(text)})

    async def _hid(self, s: KbdSession, text: str, submit: bool, clear_first: bool, ctx: ExecContext,
                   call: ToolCall) -> StepResult:
        bad = sorted({c for c in text if c not in US_LAYOUT})
        if bad:
            return StepResult(call, Status.FAILED, "hid", f"can't type {''.join(bad)!r} with the USB keyboard")
        keys: list[tuple[int, int]] = []
        if clear_first:
            keys += [BACKSPACE] * MAX_LEN
            s.typed = ""
        common = 0
        for a, b in zip(s.typed, text):
            if a != b:
                break
            common += 1
        keys += [BACKSPACE] * (len(s.typed) - common)
        keys += [US_LAYOUT[c] for c in text[common:]]
        if submit:
            keys.append(ENTER)
        n_back = (MAX_LEN if clear_first else 0) + len(s.typed) - common
        delivered = 0
        for i in range(0, len(keys), 64):
            batch = keys[i:i + 64]
            ctx.check()

            async def go(batch: list[tuple[int, int]] = batch) -> tuple[bool, bool, str, dict[str, Any]]:
                return await self.r.exec_call("hid.seq", {"iface": "kbd", "keys": [[m, u] for m, u in batch],
                                                          "interval_ms": 8}, ttl_ms=5000)
            if ctx.hold_lane:
                ok, provable, code, res = await go()
            else:
                async with self.r.lane:
                    ok, provable, code, res = await go()
            sent = int(res.get("sent", len(batch) if ok else 0)) if isinstance(res, dict) else 0
            delivered += sent
            if not ok or sent < len(batch):
                self._account(s, text, common, n_back, delivered)
                status = Status.FAILED if provable and delivered == 0 else Status.SENT_UNVERIFIED
                return StepResult(call, status, "hid", f"typed {self._typed_chars(text, common, n_back, delivered)} of {len(text)}: {code}",
                                  {"typed": self._typed_chars(text, common, n_back, delivered), "of": len(text)})
        s.typed = "" if submit else text
        return StepResult(call, Status.SENT_UNVERIFIED, "hid", "", {"typed": len(text), "of": len(text)})

    @staticmethod
    def _typed_chars(text: str, common: int, n_back: int, delivered: int) -> int:
        """Characters of `text` now believed to be in the TV field."""
        if delivered <= n_back:
            return 0
        return common + min(len(text) - common, delivered - n_back)

    def _account(self, s: KbdSession, text: str, common: int, n_back: int, delivered: int) -> None:
        if delivered <= n_back:
            s.typed = s.typed[:max(0, len(s.typed) - delivered)]
        else:
            s.typed = text[:self._typed_chars(text, common, n_back, delivered)]

    async def type_once(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        """type_text tool: a one-shot text session using the method in force."""
        s = self.open(ctx.device_id, trigger="flow")
        text = str(call.args.get("text", ""))
        r = await self.apply_revision(s, 0, text, bool(call.args.get("submit")), False, ctx)
        s.open = False
        return StepResult(call, r.status, r.channel, r.detail, r.data)
