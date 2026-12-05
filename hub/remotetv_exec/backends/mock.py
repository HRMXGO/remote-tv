"""In-memory backend for Mac development and tests.

Simulates: a USB host that is `configured` while the fake TV is on, a CEC bus
with the TV at logical address 0 (answers power/audio status, wakes on Image
View On or User Control Pressed+Power, sleeps on Standby), an IR emitter that
decodes samsung32 discrete ON/OFF/toggle, and an HDMI output.

Everything that "reaches the TV" is appended to `self.log` as dicts so tests
can assert on it. Fault injection: set `usb_override`, `cec_nack`, `ir_fail`,
`hid_timeout`, or `wol` (capability) on the instance.
"""
from __future__ import annotations

import asyncio
import json
import os
import time
from typing import Any

from ..protocol import (E_CEC_NACK, E_IR, E_UNSUPPORTED, E_USB_DOWN, E_USB_TIMEOUT,
                        ExecError)
from .base import Backend

CEC_IVO = 0x04
CEC_TEXT_VIEW_ON = 0x0D
CEC_STANDBY = 0x36
CEC_UCP = 0x44
CEC_GIVE_POWER = 0x8F
CEC_REPORT_POWER = 0x90
CEC_GIVE_AUDIO = 0x71
CEC_REPORT_AUDIO = 0x7A
CEC_ACTIVE_SOURCE = 0x82
CEC_GIVE_OSD = 0x46
CEC_SET_OSD = 0x47

IR_ON, IR_OFF, IR_TOGGLE = 0xE0E09966, 0xE0E019E6, 0xE0E040BF


def _decode_samsung32(us: list[int]) -> int | None:
    if len(us) < 67 or abs(us[0] - 4480) > 600:
        return None
    code = 0
    for i in range(32):
        sp = us[3 + 2 * i]
        code = (code << 1) | (1 if sp > 1100 else 0)
    return code


class MockBackend(Backend):
    name = "mock"

    def __init__(self, *, tv_power: str = "standby", log_path: str | None = None) -> None:
        super().__init__()
        self.tv_power = tv_power            # "on" | "standby"
        self.log: list[dict[str, Any]] = []
        self.log_path = log_path
        self.usb_override: str | None = None
        self.variant = "kbd+mouse+consumer"
        self.cec_la: int | None = None
        self.cec_pa = "1.0.0.0"
        self.cec_claim_requested = False
        self.cec_nack: set[int] = set()
        self.ir_fail = False
        self.hid_timeout = False
        self.wol = False
        self.hdmi_mode = "dark"
        self.volume = 20
        self.muted = False
        self.started = time.monotonic()

    def _record(self, **entry: Any) -> None:
        entry["t"] = round(time.monotonic() - self.started, 4)
        self.log.append(entry)
        if self.log_path:
            with open(self.log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(entry) + "\n")

    def caps(self) -> dict[str, bool]:
        return {"kbd": True, "mouse": True, "consumer": True, "cec": True, "ir_tx": True,
                "ir_rx": True, "wol": self.wol, "hdmi_out": True, "usb_rebind": True}

    def set_tv_power(self, power: str) -> None:
        if power == self.tv_power:
            return
        old_usb = self._usb()
        self.tv_power = power
        if power == "standby":
            self.emit("cec", "cec.rx", {"from": 0, "to": 15, "opcode": CEC_STANDBY, "params": []})
        new_usb = self._usb()
        if new_usb != old_usb:
            self.emit("status", "usb.state", {"state": new_usb})

    # USB
    def _usb(self) -> str:
        if self.usb_override:
            return self.usb_override
        if self.variant == "none":
            return "not attached"
        return "configured" if self.tv_power == "on" else "suspended"

    async def usb_state(self) -> str:
        return self._usb()

    async def hid_write(self, iface: str, report: bytes) -> None:
        st = self._usb()
        if st != "configured":
            raise ExecError(E_USB_DOWN, f"udc state {st}")
        if self.hid_timeout:
            await asyncio.sleep(0.1)
            raise ExecError(E_USB_TIMEOUT, "host did not take the report")
        self._record(ch="hid", iface=iface, report=report.hex())
        if iface == "consumer" and report != b"\x00\x00":
            u = report[0] | (report[1] << 8)
            if u == 0xE9:
                self.volume = min(100, self.volume + 1)
            elif u == 0xEA:
                self.volume = max(0, self.volume - 1)
            elif u == 0xE2:
                self.muted = not self.muted

    async def usb_rebind(self, variant: str) -> str:
        self.variant = variant
        self._record(ch="usb", op="rebind", variant=variant)
        st = self._usb()
        self.emit("status", "usb.state", {"state": st})
        return st

    # CEC
    async def cec_claim(self, type_: str, osd_name: str) -> dict[str, Any]:
        self.cec_claim_requested = True
        self.cec_la = 4
        self._record(ch="cec", op="claim", type=type_, osd_name=osd_name)
        self.emit("cec", "cec.state", {"configured": True, "la": 4, "pa": self.cec_pa, "hpd": True})
        return {"la": 4, "pa": self.cec_pa}

    async def cec_release(self) -> None:
        self.cec_la = None
        self._record(ch="cec", op="release")
        self.emit("cec", "cec.state", {"configured": False, "la": None, "pa": self.cec_pa, "hpd": True})

    async def cec_tx(self, frm_unregistered: bool, to: int, opcode: int, params: list[int],
                     reply_opcode: int | None, timeout_ms: int) -> dict[str, Any] | None:
        frm = 15 if frm_unregistered else (self.cec_la if self.cec_la is not None else 15)
        self._record(ch="cec", op="tx", frm=frm, to=to, opcode=opcode, params=params)
        if to in self.cec_nack or (to not in (0, 15)):
            raise ExecError(E_CEC_NACK, f"no ack from {to}")
        reply: dict[str, Any] | None = None
        if to == 0:
            if opcode in (CEC_IVO, CEC_TEXT_VIEW_ON) or (opcode == CEC_UCP and params[:1] in ([0x6D], [0x40])):
                self.set_tv_power("on")
            elif opcode == CEC_STANDBY:
                self.set_tv_power("standby")
            elif opcode == CEC_GIVE_POWER:
                reply = {"from": 0, "opcode": CEC_REPORT_POWER,
                         "params": [0x00 if self.tv_power == "on" else 0x01]}
            elif opcode == CEC_GIVE_AUDIO:
                reply = {"from": 0, "opcode": CEC_REPORT_AUDIO,
                         "params": [(0x80 if self.muted else 0) | self.volume]}
            elif opcode == CEC_GIVE_OSD:
                reply = {"from": 0, "opcode": CEC_SET_OSD, "params": list(b"TV")}
        if reply_opcode is None:
            return None
        if reply and reply["opcode"] == reply_opcode:
            return reply
        await asyncio.sleep(min(timeout_ms, 50) / 1000)
        return None

    # IR
    async def ir_tx(self, carrier_hz: int, duty_pct: int, us: list[int]) -> None:
        if self.ir_fail:
            raise ExecError(E_IR, "lirc write failed")
        code = _decode_samsung32(us)
        self._record(ch="ir", carrier_hz=carrier_hz, duty_pct=duty_pct, n=len(us),
                     code=f"0x{code:08X}" if code is not None else None)
        if code == IR_ON:
            self.set_tv_power("on")
        elif code == IR_OFF:
            self.set_tv_power("standby")
        elif code == IR_TOGGLE:
            self.set_tv_power("standby" if self.tv_power == "on" else "on")
        # Duration of the burst, roughly
        await asyncio.sleep(min(sum(us), 500_000) / 1e6 / 50)

    async def ir_learn(self, timeout_ms: int) -> list[int]:
        from ..ir import samsung32_frame
        await asyncio.sleep(min(timeout_ms, 100) / 1000)
        return samsung32_frame(IR_TOGGLE)

    async def wol_tx(self, mac: str, count: int, interval_ms: int) -> None:
        if not self.wol:
            raise ExecError(E_UNSUPPORTED, "executor has no network")
        self._record(ch="wol", mac=mac, count=count)
        self.set_tv_power("on")

    async def hdmi_set(self, mode: str) -> str:
        self.hdmi_mode = mode
        self._record(ch="hdmi", op="set", mode=mode)
        return mode

    async def hdmi_show(self, title: str, code: str, qr_text: str) -> None:
        self.hdmi_mode = "pairing"
        self._record(ch="hdmi", op="show", title=title, code=code)

    async def status(self) -> dict[str, Any]:
        return {
            "usb": {"state": self._usb(), "variant": self.variant},
            "cec": {"la": self.cec_la, "pa": self.cec_pa, "configured": self.cec_la is not None},
            "hdmi": {"hpd": True, "mode": self.hdmi_mode},
            "ir": {"tx": True, "rx": True},
            "temp_c": 45.0,
            "throttled": "0x0",
            "uptime_s": int(time.monotonic() - self.started),
            "mock": {"tv_power": self.tv_power, "pid": os.getpid()},
        }
