"""High-level executor actions returning interfaces.StepResult, for the brain's router.

Status mapping (plan 4.6, 4.7):
  ok                         -> verified when a readback confirms, else sent_unverified
  E_UNSUPPORTED              -> unsupported
  other not-delivered errors -> failed, data["delivery"] = "not_delivered" (fallback allowed)
  ambiguous errors           -> sent_unverified, data["delivery"] = "ambiguous" (never resend
                                a relative action; a running sequence stops)
"""
from __future__ import annotations

from typing import Any

from ..interfaces import ExecutorClient, Status, StepResult, ToolCall
from . import keymap


def to_step(call: ToolCall, channel: str, res: dict[str, Any], *,
            verified: bool = False, detail: str = "") -> StepResult:
    data = {"delivery": res.get("delivery"), "r": res.get("r") or {}}
    if res.get("ok"):
        return StepResult(call, Status.VERIFIED if verified else Status.SENT_UNVERIFIED,
                          channel, detail or "sent", data)
    err = res.get("err", "E_INTERNAL")
    data["err"] = err
    msg = f"{err}: {res.get('msg', '')}".strip(": ")
    if err == "E_UNSUPPORTED":
        return StepResult(call, Status.UNSUPPORTED, channel, msg, data)
    if res.get("delivery") == "not_delivered":
        return StepResult(call, Status.FAILED, channel, msg, data)
    return StepResult(call, Status.SENT_UNVERIFIED, channel, f"ambiguous: {msg}", data)


class ExecutorOps:
    def __init__(self, client: ExecutorClient) -> None:
        self.client = client

    async def hid_key(self, key: str, call: ToolCall | None = None, *, ttl_ms: int = 1500) -> StepResult:
        call = call or ToolCall("key", {"key": key})
        a = keymap.hid_key(key)
        if a is None:
            return StepResult(call, Status.UNSUPPORTED, "hid", f"no HID mapping for {key}")
        return to_step(call, "hid", await self.client.call("hid.key", a, ttl_ms=ttl_ms))

    async def hid_long_press(self, key: str, hold_ms: int, call: ToolCall | None = None) -> StepResult:
        call = call or ToolCall("key", {"key": key, "hold_ms": hold_ms})
        a = keymap.hid_key(key)
        if a is None:
            return StepResult(call, Status.UNSUPPORTED, "hid", f"no HID mapping for {key}")
        a = dict(a, action="down", hold_ms=hold_ms)
        return to_step(call, "hid", await self.client.call("hid.key", a))

    async def hid_mouse(self, dx: int, dy: int, *, wheel: int = 0, click: bool = False,
                        call: ToolCall | None = None) -> StepResult:
        call = call or ToolCall("pointer", {"dx": dx, "dy": dy})
        a = {"dx": dx, "dy": dy, "wheel": wheel, "buttons": 1 if click else 0}
        return to_step(call, "hid", await self.client.call("hid.mouse", a, ttl_ms=500))

    async def hid_type(self, typed: str, new: str, call: ToolCall | None = None) -> tuple[StepResult, str]:
        """Turn the TV field from `typed` into `new` (plan 6.9). Returns (result, what is now on the TV).
        Stops at the first failed batch; result data has `sent` and `total` key counts."""
        call = call or ToolCall("type_text", {"text": new})
        try:
            batches = keymap.typing_batches(typed, new)
        except ValueError as e:
            return StepResult(call, Status.FAILED, "hid", str(e), {"delivery": "not_delivered"}), typed
        back, rest = keymap.typing_edit(typed, new)
        total = back + len(rest)
        sent = 0
        res: dict[str, Any] = {"ok": True, "delivery": "done", "r": {}}
        for b in batches:
            res = await self.client.call("hid.seq", {"iface": "kbd", "keys": b, "interval_ms": 0},
                                         ttl_ms=5000)
            n = (res.get("r") or {}).get("sent", len(b) if res.get("ok") else 0)
            sent += n
            if not res.get("ok"):
                break
        # Reconstruct what reached the TV: backspaces first, then characters.
        keep = len(typed) - min(sent, back)
        on_tv = typed[:keep] + (rest[: max(0, sent - back)] if sent > back else "")
        progress = f"typed {sent} of {total} keys"
        step = to_step(call, "hid", res, detail=progress)
        step.data.update({"sent": sent, "total": total})
        if not res.get("ok"):
            step.detail = f"{progress}; {step.detail}"
            if sent:   # some keys reached the TV: never "safe to retry elsewhere"
                step.data["delivery"] = "partial"
        return step, on_tv

    async def ir_key(self, key: str, call: ToolCall | None = None, *, repeat: int = 0) -> StepResult:
        call = call or ToolCall("key", {"key": key})
        code = keymap.ir_code(key)
        if code is None:
            return StepResult(call, Status.UNSUPPORTED, "ir", f"no IR code for {key}")
        return to_step(call, "ir", await self.client.call(
            "ir.tx", {"proto": "samsung32", "code": code, "repeat": repeat}))

    async def cec_claim(self) -> dict[str, Any]:
        return await self.client.call("cec.claim", {"type": "playback", "osd_name": "Remote TV"}, ttl_ms=5000)

    async def cec_wake(self, call: ToolCall | None = None, *, opcode: int = keymap.CEC_IMAGE_VIEW_ON) -> StepResult:
        """Plan 5.4 rule 1: claim, then the wake message (Image View On by default)."""
        call = call or ToolCall("power", {"state": "on"})
        claim = await self.cec_claim()
        if not claim.get("ok") and claim.get("err") == "E_UNSUPPORTED":
            return to_step(call, "cec", claim)
        params = [0x6D] if opcode == keymap.CEC_USER_CONTROL_PRESSED else []
        res = await self.client.call("cec.tx", {"to": keymap.CEC_TV, "opcode": opcode, "params": params},
                                     ttl_ms=5000)
        if res.get("ok") and opcode == keymap.CEC_USER_CONTROL_PRESSED:
            await self.client.call("cec.tx", {"to": keymap.CEC_TV, "opcode": keymap.CEC_USER_CONTROL_RELEASED},
                                   ttl_ms=5000)
        return to_step(call, "cec", res)

    async def cec_standby(self, call: ToolCall | None = None) -> StepResult:
        """Standby addressed to the TV (logical address 0), never broadcast (plan 6.6)."""
        call = call or ToolCall("power", {"state": "off"})
        return to_step(call, "cec", await self.client.call(
            "cec.tx", {"to": keymap.CEC_TV, "opcode": keymap.CEC_STANDBY}, ttl_ms=5000))

    async def cec_power_status(self) -> str | None:
        """'on' | 'standby' | None. Only call when other evidence suggests the TV is on (5.4 rule 3)."""
        res = await self.client.call("cec.tx", {"to": keymap.CEC_TV, "opcode": keymap.CEC_GIVE_POWER_STATUS,
                                                "reply_opcode": keymap.CEC_REPORT_POWER_STATUS,
                                                "timeout_ms": 1000}, ttl_ms=5000)
        reply = (res.get("r") or {}).get("reply") if res.get("ok") else None
        if not reply or not reply.get("params"):
            return None
        return keymap.CEC_POWER_STATUS.get(reply["params"][0])

    async def usb_state(self) -> str | None:
        res = await self.client.call("status.get", {})
        return ((res.get("r") or {}).get("usb") or {}).get("state") if res.get("ok") else None

    async def show_pairing(self, code: str, url: str) -> dict[str, Any]:
        await self.client.call("hdmi.set", {"mode": "pairing"}, ttl_ms=5000)
        return await self.client.call("hdmi.show", {"title": "Remote TV pairing", "code": code,
                                                    "qr_text": url}, ttl_ms=5000)
