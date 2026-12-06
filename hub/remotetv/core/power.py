"""Power on / off / landing (plan 6.6). Arm B (no executor) is WoL + network evidence only."""
from __future__ import annotations

import asyncio
import logging
import time
from ..interfaces import Status, StepResult, ToolCall, TVState
from .router import ChannelRouter, ExecContext

log = logging.getLogger(__name__)

# Same text and hint as the shared PowerSequencer (mobile/shared). Every wake path failed: the TV
# is in deep standby and doesn't take WoL ("Power On with Mobile" off), or the MAC is wrong.
POWER_ON_FAILED = ("The TV didn't turn on. Use its remote this time. So this remote can turn it on next time: "
                   "on the TV, open Settings > General > Network > Expert Settings and turn on Power On with Mobile.")
POWER_ON_HINT = "power_on_with_mobile"

IR_DISCRETE_ON = "0xE0E09966"
IR_DISCRETE_OFF = "0xE0E019E6"
CEC_IMAGE_VIEW_ON = 0x04
CEC_STANDBY = 0x36


class PowerSequencer:
    def __init__(self, router: ChannelRouter) -> None:
        self.r = router
        self.p = router.p

    async def _state(self) -> TVState:
        try:
            st = await asyncio.wait_for(self.r.driver.get_state(), timeout=3.0)
        except Exception:
            st = TVState()
        self.r.state.apply_tv_state(st)
        return st

    async def _sleep(self, ctx: ExecContext, s: float) -> None:
        try:
            await asyncio.wait_for(ctx.cancel.wait(), timeout=s)
        except asyncio.TimeoutError:
            return
        ctx.check()

    async def _ws_answers(self) -> bool:
        """'WebSocket session answers a request' (4.4, candidate strong). Never raises a pairing prompt."""
        pre = getattr(self.r.driver, "prewarm", None)
        try:
            await asyncio.wait_for(pre() if pre else self.r.driver.connect(), timeout=3.0)
        except Exception:
            return False
        cs = getattr(self.r.driver, "connection_state", None)
        return cs in (None, "connected")

    async def _verify_on(self, ctx: ExecContext, was_reachable: bool, timeout_ms: int) -> str | None:
        """Poll for strong 'on' evidence. Returns the evidence description or None."""
        deadline = time.monotonic() + timeout_ms / 1000
        tried_ws = False
        while time.monotonic() < deadline:
            ctx.check()
            st = await self._state()
            if st.power == "on":
                if st.evidence.get("power") == "strong":
                    return "strong power evidence from the TV"
                if not was_reachable:
                    self.r.state.set("power", "on", "transition", "strong")
                    return "TV started answering after the wake signal"
                if not tried_ws:
                    tried_ws = True
                    if await self._ws_answers():
                        self.r.state.set("power", "on", "samsung_ws", "strong")
                        return "remote-control session answers"
            await self._sleep(ctx, self.p.wake.poll_ms / 1000)
        return None

    async def _cec_wake(self) -> bool:
        ok, _, code, _ = await self.r.cec(CEC_IMAGE_VIEW_ON)
        if not ok:
            log.info("CEC wake failed: %s", code)
        return ok

    async def power_on(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        t0 = time.monotonic()
        # 1-2. Gather evidence without transmitting on CEC.
        st = await self._state()
        strong_on = st.power == "on" and st.evidence.get("power") == "strong"
        if strong_on:
            return StepResult(call, Status.VERIFIED, None, "TV is already on")
        if st.power == "on" and await self._ws_answers():
            self.r.state.set("power", "on", "samsung_ws", "strong")
            return StepResult(call, Status.VERIFIED, "samsung_ws", "TV is already on")
        was_reachable = st.power == "on"
        standby_strong = st.power in ("standby", "off") and st.evidence.get("power") == "strong"
        sent: list[str] = []
        # 3a. Network standby: KEY_POWER over the WebSocket. The driver sends it only if the TV's
        # REST just answered PowerState "standby" (KEY_POWER toggles); deep standby (REST
        # unreachable) is WoL only. Same order as the shared PowerSequencer.
        pk = getattr(self.r.driver, "power_key_if_standby", None)
        if pk is not None:
            try:
                r = await asyncio.wait_for(pk(), timeout=5.0)
                if r.status == Status.SENT_UNVERIFIED:
                    sent.append("samsung_ws")
                elif r.status == Status.FAILED:
                    log.info("KEY_POWER from network standby not sent: %s", r.detail)
            except Exception as e:
                log.info("KEY_POWER from network standby failed: %s", e)
        # 3b. First burst: harmless signals that don't touch the input. WoL can't turn an on TV
        # off, so it goes after the key anyway.
        try:
            r = await asyncio.wait_for(self.r.driver.wake_on_lan(), timeout=3.0)
            if r.status != Status.FAILED:
                sent.append("wol")
        except Exception as e:
            log.info("WoL failed: %s", e)
        if self.r.has_cap("wol") and self.r.cfg.tv.get("mac_wired"):
            for mac in filter(None, [self.r.cfg.tv.get("mac_wired"), self.r.cfg.tv.get("mac_wireless")]):
                ok, *_ = await self.r.exec_call("wol.tx", {"mac": mac, "count": 3, "interval_ms": 100})
                if ok and "wol" not in sent:
                    sent.append("wol")
        if self.p.ir_enabled and self.p.ir_discrete_on == "proven" and self.r.has_cap("ir_tx"):
            ok, *_ = await self.r.exec_call("ir.tx", {"proto": "samsung32", "code": IR_DISCRETE_ON, "repeat": 0})
            if ok:
                sent.append("ir")
        # 4. CEC wake: now if it can't move the input or standby is strong; otherwise held.
        cec_held = False
        cec_sent = False
        if self.r.has_cap("cec"):
            if self.p.cec_ivo_input_effect == "none" or standby_strong:
                cec_sent = await self._cec_wake()
                if cec_sent:
                    sent.append("cec")
            else:
                cec_held = True
        if not sent and not cec_held:
            return StepResult(call, Status.FAILED, None,
                              "No wake signal could be sent (the TV's MAC isn't known). " + POWER_ON_FAILED,
                              {"sent": [], "hint": POWER_ON_HINT})
        # 5. Verify.
        ev = await self._verify_on(ctx, was_reachable, self.p.wake.evidence_timeout_ms)
        # 6. Still not on.
        if ev is None and cec_held:
            ans = await ctx.confirm("I can't tell whether the TV is on. Wake it anyway? This may switch the TV "
                                    "to the hub's input.") if ctx.confirm else None
            if ans is None and ctx.confirm is None:
                return StepResult(call, Status.NEEDS_CONFIRMATION, None, "TV did not answer; open the app to confirm a CEC wake")
            if ans:
                cec_sent = await self._cec_wake()
                if cec_sent:
                    sent.append("cec")
                    ev = await self._verify_on(ctx, was_reachable, self.p.wake.evidence_timeout_ms)
            else:
                return StepResult(call, Status.CANCELLED, None, "Not woken", data={"reason": "user"})
        if ev is None:
            log.info("power on: sent %s, no answer within %d ms", sent, self.p.wake.evidence_timeout_ms)
            return StepResult(call, Status.FAILED, sent[0] if sent else None, POWER_ON_FAILED,
                              {"sent": sent, "hint": POWER_ON_HINT})
        channel = sent[0] if sent else None
        # 8. Readiness wait: WebSocket connected, then UI-ready.
        ws_ok = await self._wait_ws(ctx)
        await self._sleep(ctx, self.p.wake.ui_ready_ms / 1000)
        # 9. Landing.
        landing = await self._land(ctx, force_home=cec_sent)
        detail = "TV is on" + ("" if ws_ok else " (remote-control session not ready yet)") + (f"; {landing}" if landing else "")
        return StepResult(call, Status.VERIFIED, channel, detail,
                          {"sent": sent, "evidence": ev, "elapsed_ms": int((time.monotonic() - t0) * 1000)})

    async def _wait_ws(self, ctx: ExecContext) -> bool:
        deadline = time.monotonic() + self.p.wake.ws_wait_ms / 1000
        while time.monotonic() < deadline:
            ctx.check()
            if await self._ws_answers():
                self.r.state.channels["samsung_ws"] = "connected"
                return True
            await self._sleep(ctx, 0.5)
        self.r.state.channels["samsung_ws"] = "down"
        return False

    async def _land(self, ctx: ExecContext, force_home: bool) -> str:
        policy = self.p.landing
        if force_home and policy == "leave":
            policy = "home"
        if policy == "home":
            r = await self.r._in_lane(ctx, lambda: self.r.key_tap("home"))
            return "went Home" if r.status == Status.SENT_UNVERIFIED else f"landing Home failed: {r.detail}"
        if policy.startswith("app:"):
            r = await self.r.execute(ToolCall("launch_app", {"app": policy[4:]}), ctx)
            return r.detail
        if policy == "last_app" and self.r.state.get("app"):
            r = await self.r.execute(ToolCall("launch_app", {"app": self.r.state.get("app")}), ctx)
            return r.detail
        return ""

    async def power_off(self, call: ToolCall, ctx: ExecContext) -> StepResult:
        sent: list[str] = []
        if self.r.has_cap("cec"):
            ok, *_ = await self.r.cec(CEC_STANDBY)
            if ok:
                sent.append("cec")
        if not sent and self.p.ir_enabled and self.r.has_cap("ir_tx"):
            ok, *_ = await self.r.exec_call("ir.tx", {"proto": "samsung32", "code": IR_DISCRETE_OFF, "repeat": 0})
            if ok:
                sent.append("ir")
        if not sent:
            # Only the network power key is left: a toggle. Send it only with strong "on" evidence.
            st = await self._state()
            strong = st.power == "on" and st.evidence.get("power") == "strong"
            if not strong and st.power == "on" and await self._ws_answers():
                strong = True
            if not strong:
                if st.power is None and not ctx.confirm:
                    return StepResult(call, Status.NEEDS_CONFIRMATION, None, "TV looks off already; open the app to send the power key")
                q = ("The TV doesn't seem to be on. The power key toggles, so it might turn the TV on. Send it anyway?"
                     if st.power is None else
                     "I can't confirm the TV is on, and the power key toggles. Send it anyway?")
                ans = await ctx.confirm(q) if ctx.confirm else None
                if not ans:
                    if ans is None:
                        return StepResult(call, Status.NEEDS_CONFIRMATION, None, q)
                    return StepResult(call, Status.CANCELLED, None, "Power key not sent", {"reason": "user"})
            r = await self.r._in_lane(ctx, lambda: self.r.key_tap("power"))
            if r.status != Status.SENT_UNVERIFIED:
                return StepResult(call, r.status, r.channel, r.detail)
            sent.append(r.channel or "samsung_ws")
        # Verification needs a strong standby signal; REST going quiet is weak (answers ~1 min after off).
        await self._sleep(ctx, 0.3)
        st = await self._state()
        if st.power in ("standby", "off") and st.evidence.get("power") == "strong":
            return StepResult(call, Status.VERIFIED, sent[0], "TV is off")
        self.r.state.set("power", "standby" if st.power is None else st.power, "hub_command", "weak")
        return StepResult(call, Status.SENT_UNVERIFIED, sent[0], "Sent power off")


def attach(router: ChannelRouter) -> PowerSequencer:
    ps = PowerSequencer(router)
    router.power = ps
    return ps

