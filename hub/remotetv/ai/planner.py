"""Tier 2 planner: utterance + state -> validated, risk-checked tool calls (plan 6.3, 6.10, 6.11).

Contract with the brain (see docs/impl/REPORT_ai.md):
- `plan()` returns ToolCalls ready for the Router, with entities normalized
  (`launch_app.app` / `search_app.app` are catalog app_ids, `switch_input.source`
  is a canonical input name).
- If the plan needs confirmation, `plan()` returns ONE `ask_user` call whose args
  carry an extra `confirmation` object ({"id", "reasons", "calls"}) and options
  ["Confirm", "Cancel"]. When the chosen option comes back as a new request
  (HUB_API.md `nl.ask`), `plan("Confirm")` returns the stored calls and
  `plan("Cancel")` raises PlanningError(status=cancelled). Alternatively call
  `planner.confirm(id)`. Expires after 60 s; fail-closed if unanswered.
- If the plan is refused (e.g. typing a PIN), `plan()` returns ONE `ask_user`
  with an explanation and empty options; nothing changes TV state.
- If no safe plan can be produced, `plan()` raises PlanningError (status failed,
  message "I couldn't turn that into a safe action").
- If no model replied at all, the message is UNREACHABLE_MESSAGE; with `[ai.wake]` (a `waker`)
  the planner first asks the AI computer to start the model and says what it is doing instead
  (wake.MESSAGES: waking up / just became ready / couldn't start / computer off or offline).
"""
from __future__ import annotations

import logging
import time
import uuid
from dataclasses import dataclass, field
from typing import Any

from remotetv.interfaces import AppInfo, Status, ToolCall, TVState

from . import prompt, risk
from .providers.base import Provider, ProviderError, ProviderReply, Turn
from .validate import PathInfo, PlanContext, ValidationError, validate_plan
from .wake import wake_message

log = logging.getLogger("remotetv.ai")

FAIL_MESSAGE = "I couldn't turn that into a safe action"
# every provider failed before replying (server down, refused, timed out): say so, not "unsafe"
UNREACHABLE_MESSAGE = ("The AI isn't answering right now, so only simple commands work "
                       "(like \"open netflix\" or \"volume 20\")")


def no_model_replied(attempts: list[dict[str, Any]]) -> bool:
    return bool(attempts) and all("kind" in a or "skipped" in a or a.get("error") == "deadline"
                                  for a in attempts)
POLICIES = ("cloud_first", "local_first", "local_only", "ordered")
CONFIRM_WORDS = {"confirm", "yes", "yes confirm", "go ahead", "do it"}
CANCEL_WORDS = {"cancel", "no", "stop", "never mind", "nevermind"}


class PlanningError(RuntimeError):
    def __init__(self, message: str = FAIL_MESSAGE, *, status: Status = Status.FAILED,
                 attempts: list[dict[str, Any]] | None = None) -> None:
        super().__init__(message)
        self.status = status
        self.attempts = attempts or []


@dataclass
class PlanResult:
    calls: list[ToolCall]
    status: Status | None = None        # None = ready to run; NEEDS_CONFIRMATION; UNSUPPORTED; FAILED
    message: str = ""
    provider: str | None = None
    risk: risk.RiskVerdict = field(default_factory=risk.RiskVerdict)
    attempts: list[dict[str, Any]] = field(default_factory=list)
    elapsed_ms: float = 0.0
    confirmation_id: str | None = None


def describe(call: ToolCall) -> str:
    a = call.args
    n = call.name
    if n == "power":
        return f"turn the TV {a.get('state')}"
    if n == "set_volume":
        return f"set volume to {a.get('level')}"
    if n == "adjust_volume":
        return f"change volume by {a.get('delta'):+d}" if isinstance(a.get("delta"), int) else "change volume"
    if n == "launch_app":
        return f"open {a.get('app')}"
    if n == "search_app":
        return f"search {a.get('app')} for \"{a.get('query')}\""
    if n == "type_text":
        return f"type \"{a.get('text')}\"" + (" and submit" if a.get("submit") else "")
    if n == "press_keys":
        keys = ", ".join(k.replace("KEY_", "") for k in a.get("keys", []))
        rep = a.get("repeat") or 1
        return f"press {keys}" + (f" ×{rep}" if rep > 1 else "")
    if n == "navigate_menu":
        return f"run \"{a.get('target')}\"" + (f" = {a.get('value')}" if a.get("value") else "")
    if n == "run_macro":
        return f"run macro \"{a.get('name')}\""
    return n.replace("_", " ")


class LLMPlanner:
    """Implements interfaces.Planner."""

    def __init__(self, providers: list[Provider], *, policy: str = "cloud_first",
                 deadline_s: float = 8.0, max_turns: int = 3, provider_timeout_s: float | None = None,
                 inputs: tuple[str, ...] | None = None, paths: list[PathInfo] | None = None,
                 macros: list[PathInfo] | None = None, app_aliases: dict[str, str] | None = None,
                 context_ttl_s: float = 120.0, confirm_ttl_s: float = 60.0, waker: Any = None) -> None:
        if policy not in POLICIES:
            raise ValueError(f"policy must be one of {POLICIES}")
        self.providers = providers
        self.policy = policy
        self.deadline_s = deadline_s
        self.max_turns = max_turns
        self.provider_timeout_s = provider_timeout_s
        self.inputs = tuple(inputs) if inputs else PlanContext().inputs
        self.paths = {p.name: p for p in (paths or [])}
        self.macros = {m.name: m for m in (macros or [])}
        self.app_aliases = dict(app_aliases or {})
        self.context_ttl_s = context_ttl_s
        self.confirm_ttl_s = confirm_ttl_s
        self.waker = waker          # wake.AIWaker from [ai.wake], or None (model always on)
        self._history: list[tuple[float, str, list[ToolCall]]] = []
        self._pending: dict[str, tuple[float, list[ToolCall]]] = {}

    # -- policy -------------------------------------------------------------
    def provider_order(self) -> list[Provider]:
        local = [p for p in self.providers if p.local]
        cloud = [p for p in self.providers if not p.local]
        if self.policy == "local_only":
            return local
        if self.policy == "local_first":
            return local + cloud
        if self.policy == "cloud_first":
            return cloud + local
        return list(self.providers)

    # -- context ------------------------------------------------------------
    def history(self) -> list[tuple[str, list[ToolCall]]]:
        now = time.monotonic()
        self._history = [h for h in self._history if now - h[0] <= self.context_ttl_s][-2:]
        return [(t, c) for _, t, c in self._history]

    def remember(self, text: str, calls: list[ToolCall]) -> None:
        """Record a completed turn (the brain may also call this for Tier 1 turns)."""
        self._history.append((time.monotonic(), text, list(calls)))
        self._history = self._history[-2:]

    def clear_context(self) -> None:
        self._history.clear()

    # -- confirmation -------------------------------------------------------
    def confirm(self, confirmation_id: str) -> list[ToolCall] | None:
        item = self._pending.pop(confirmation_id, None)
        if not item or time.monotonic() - item[0] > self.confirm_ttl_s:
            return None
        return item[1]

    def cancel(self, confirmation_id: str) -> None:
        self._pending.pop(confirmation_id, None)

    # -- planning -----------------------------------------------------------
    def context(self, apps: list[AppInfo]) -> PlanContext:
        return PlanContext(apps=list(apps), inputs=self.inputs, paths=self.paths,
                           macros=self.macros, app_aliases=self.app_aliases)

    async def plan(self, text: str, state: TVState, apps: list[AppInfo]) -> list[ToolCall]:
        r = await self.plan_detailed(text, state, apps)
        if r.status in (Status.FAILED, Status.CANCELLED):
            raise PlanningError(r.message, status=r.status, attempts=r.attempts)
        return r.calls

    def _answer_pending(self, text: str) -> PlanResult | None:
        """The brain sends a chosen ask_user option back as a new request (HUB_API.md)."""
        word = text.strip().strip(".!").casefold()
        if word not in CONFIRM_WORDS and word not in CANCEL_WORDS:
            return None
        now = time.monotonic()
        live = [(t, k) for k, (t, _c) in self._pending.items() if now - t <= self.confirm_ttl_s]
        if not live:
            return None
        cid = max(live)[1]
        if word in CANCEL_WORDS:
            self.cancel(cid)
            return PlanResult([], Status.CANCELLED, "Cancelled. Nothing was changed.", "confirmation")
        calls = self.confirm(cid) or []
        self.remember(text, calls)
        return PlanResult(calls, None, "", "confirmation", confirmation_id=cid)

    async def plan_detailed(self, text: str, state: TVState, apps: list[AppInfo]) -> PlanResult:
        t0 = time.monotonic()
        answered = self._answer_pending(text)
        if answered is not None:
            return answered
        deadline = t0 + self.deadline_s
        ctx = self.context(apps)
        user_msg = prompt.build_user_message(text, state, ctx, self.history())
        attempts: list[dict[str, Any]] = []
        order = self.provider_order()
        if not order:
            return PlanResult([], Status.FAILED, "No AI provider is configured for this mode",
                              attempts=attempts, elapsed_ms=0.0)
        for prov in order:
            remaining = deadline - time.monotonic()
            if remaining <= 0.05:
                attempts.append({"provider": prov.name, "skipped": "deadline"})
                break
            result = await self._try_provider(prov, user_msg, text, state, ctx, deadline, attempts)
            if result is not None:
                result.attempts = attempts
                result.elapsed_ms = (time.monotonic() - t0) * 1000
                log.info("tier2 plan provider=%s status=%s steps=%d ms=%.0f", result.provider,
                         result.status, len(result.calls), result.elapsed_ms)
                return result
        log.info("tier2 plan failed attempts=%s", attempts)
        msg = await self._no_reply_message(deadline) if no_model_replied(attempts) else FAIL_MESSAGE
        return PlanResult([], Status.FAILED, msg, attempts=attempts,
                          elapsed_ms=(time.monotonic() - t0) * 1000)

    async def _no_reply_message(self, deadline: float) -> str:
        """No model answered. With [ai.wake], ask the AI computer to start it (one call, bounded by
        the waker's timeout and what is left of the planning budget) and say what it is doing."""
        left = deadline - time.monotonic()
        if self.waker is None or left < 0.1:
            return UNREACHABLE_MESSAGE
        return wake_message(await self.waker.wake(timeout=min(self.waker.timeout_s, left)))

    async def _try_provider(self, prov: Provider, user_msg: str, text: str, state: TVState,
                            ctx: PlanContext, deadline: float,
                            attempts: list[dict[str, Any]]) -> PlanResult | None:
        transcript: list[Turn] = [{"role": "user", "text": user_msg}]
        repaired = False
        for turn in range(self.max_turns):
            remaining = deadline - time.monotonic()
            if remaining <= 0.05:
                attempts.append({"provider": prov.name, "turn": turn, "error": "deadline"})
                return None
            ptimeout = getattr(prov, "timeout_s", None) or self.provider_timeout_s
            timeout = min(remaining, ptimeout or remaining)
            try:
                reply = await prov.complete(prompt.SYSTEM_PROMPT, transcript, timeout=timeout)
            except ProviderError as e:
                attempts.append({"provider": prov.name, "turn": turn, "error": str(e), "kind": e.kind})
                return None
            rec: dict[str, Any] = {"provider": prov.name, "turn": turn, "ms": round(reply.total_ms),
                                   "ttft_ms": reply.ttft_ms and round(reply.ttft_ms),
                                   "calls": [c.name for c in reply.calls]}
            attempts.append(rec)
            try:
                calls = self._convert(reply)
                calls = validate_plan(calls, ctx)
                verdict = risk.assess(calls, text, state, ctx)
                if verdict.action == "reject":
                    raise ValidationError("; ".join(verdict.reasons))
            except ValidationError as e:
                rec["invalid"] = str(e)
                if repaired:
                    return None
                repaired = True
                transcript.append({"role": "assistant", "reply": reply})
                transcript.append(self._repair_turn(reply, str(e)))
                continue
            return self._finish(prov, text, calls, verdict)
        return None

    @staticmethod
    def _convert(reply: ProviderReply) -> list[ToolCall]:
        if not reply.calls:
            raise ValidationError("you replied with text; every answer must be tool calls "
                                  "(use ask_user for questions or explanations)")
        out = []
        for c in reply.calls:
            if c.args is None:
                raise ValidationError(f"{c.name}: {c.parse_error or 'arguments could not be parsed'}")
            out.append(ToolCall(name=c.name, args=dict(c.args)))
        return out

    @staticmethod
    def _repair_turn(reply: ProviderReply, error: str) -> Turn:
        msg = (f"Plan rejected, nothing was executed. Error: {error}. "
               "Reply with a corrected complete plan as tool calls, or ask_user.")
        if not reply.calls:
            return {"role": "user", "text": msg}
        return {"role": "tool_results",
                "results": [(c.id, msg if i == 0 else "Not executed (plan rejected).", True)
                            for i, c in enumerate(reply.calls)]}

    def _finish(self, prov: Provider, text: str, calls: list[ToolCall],
                verdict: risk.RiskVerdict) -> PlanResult:
        if verdict.action == "refuse":
            msg = verdict.reasons[-1]
            q = ToolCall("ask_user", {"question": msg[0].upper() + msg[1:] + ".", "options": []})
            return PlanResult([q], Status.UNSUPPORTED, msg, prov.name, verdict)
        if verdict.action == "confirm":
            cid = uuid.uuid4().hex[:12]
            self._pending = {k: v for k, v in self._pending.items()
                             if time.monotonic() - v[0] <= self.confirm_ttl_s}
            self._pending[cid] = (time.monotonic(), calls)
            summary = "; then ".join(describe(c) for c in calls)
            q = ToolCall("ask_user", {
                "question": f"Confirm: {summary}? ({'; '.join(dict.fromkeys(verdict.reasons))})",
                "options": ["Confirm", "Cancel"],
                "confirmation": {"id": cid, "reasons": verdict.reasons,
                                 "calls": [{"name": c.name, "args": c.args} for c in calls]},
            })
            return PlanResult([q], Status.NEEDS_CONFIRMATION, q.args["question"], prov.name, verdict,
                              confirmation_id=cid)
        if not (len(calls) == 1 and calls[0].name == "ask_user"):
            self.remember(text, calls)
        return PlanResult(calls, None, "", prov.name, verdict)

    async def close(self) -> None:
        for p in self.providers:
            try:
                await p.close()
            except Exception:  # pragma: no cover
                log.exception("closing provider %s", p.name)
        if self.waker is not None:
            await self.waker.close()
