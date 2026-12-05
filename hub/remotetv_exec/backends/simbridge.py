"""Mock backend wired to the Samsung simulator (`sim/`), for the Mac demo and end-to-end tests.

The plain mock keeps its own pretend TV, so a CEC Standby or a USB keystroke never reaches
the simulator the hub's network driver talks to. This backend makes them one TV:

- before each USB/CEC/IR action it reads the simulator's power (`GET /_sim/state`), so the
  USB host is `configured` only while the simulated TV is on (plan 5.6);
- CEC Image View On / Standby and IR discrete ON/OFF/toggle change the simulator's power
  (`POST /_sim/power`, reason `cec` / `ir`);
- USB keyboard / consumer reports are decoded back to keys or characters and delivered with
  `POST /_sim/usb` (navigation keys act like remote keys; characters edit the open keyboard).

Dev only: the real executor knows no characters and no Samsung keys (plan 4.2). Decoding
here uses the brain's own tables, read-only.
"""
from __future__ import annotations

import logging
from typing import Any

import aiohttp

from .mock import MockBackend

log = logging.getLogger("remotetv_exec.simbridge")


def _reverse_tables() -> tuple[dict[tuple[int, int], str], dict[tuple[str, int], str]]:
    from remotetv.execclient.keymap import HID_KEYS, SAMSUNG_TO_LOGICAL, US_LAYOUT
    chars: dict[tuple[int, int], str] = {}
    for ch, (mods, usage) in US_LAYOUT.items():
        if ch not in ("\n",):
            chars.setdefault((mods, usage), ch)
    logical_to_samsung: dict[str, str] = {}
    for samsung, logical in SAMSUNG_TO_LOGICAL.items():
        logical_to_samsung.setdefault(logical, samsung)
    keys: dict[tuple[str, int], str] = {}
    for logical, (iface, usage, _mods) in HID_KEYS.items():
        samsung = logical_to_samsung.get(logical)
        if samsung:
            keys.setdefault((iface, usage), samsung)
    keys[("kbd", 0x28)] = "KEY_ENTER"
    keys[("kbd", 0x29)] = "KEY_RETURN"
    return chars, keys


class SimBridgeBackend(MockBackend):
    name = "mock+sim"

    def __init__(self, sim_url: str, **kw: Any) -> None:
        super().__init__(**kw)
        self.sim_url = sim_url.rstrip("/")
        self._http: aiohttp.ClientSession | None = None
        self._chars, self._keys = _reverse_tables()

    async def start(self) -> None:
        self._http = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=2.0))
        await self._sync()

    async def stop(self) -> None:
        if self._http:
            await self._http.close()
            self._http = None

    async def _sim(self, method: str, path: str, body: dict[str, Any] | None = None) -> dict[str, Any] | None:
        if self._http is None:
            self._http = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=2.0))
        try:
            async with self._http.request(method, self.sim_url + path, json=body) as r:
                return await r.json()
        except Exception as e:  # noqa: BLE001 - the sim being down looks like a TV off the bus
            log.warning("simulator %s %s failed: %s", method, path, e)
            return None

    async def _sync(self) -> None:
        st = await self._sim("GET", "/_sim/state")
        if st and st.get("power") in ("on", "standby"):
            MockBackend.set_tv_power(self, st["power"])

    async def _push_power(self, before: str, reason: str) -> None:
        if self.tv_power != before:
            await self._sim("POST", "/_sim/power", {"state": self.tv_power, "reason": reason})

    # USB
    async def usb_state(self) -> str:
        await self._sync()
        return await super().usb_state()

    async def hid_write(self, iface: str, report: bytes) -> None:
        await self._sync()
        await super().hid_write(iface, report)      # raises E_USB_DOWN while the TV sleeps
        if iface == "kbd" and len(report) >= 3 and report[2]:
            mods, usage = report[0], report[2]
            if usage == 0x2A:
                await self._sim("POST", "/_sim/usb", {"backspace": 1})
            elif ("kbd", usage) in self._keys and (mods, usage) not in self._chars:
                await self._sim("POST", "/_sim/usb", {"key": self._keys[("kbd", usage)]})
            elif (mods, usage) in self._chars:
                await self._sim("POST", "/_sim/usb", {"char": self._chars[(mods, usage)]})
        elif iface == "consumer" and len(report) >= 2 and (report[0] or report[1]):
            usage = report[0] | (report[1] << 8)
            key = self._keys.get(("consumer", usage))
            if key:
                await self._sim("POST", "/_sim/usb", {"key": key})

    # CEC / IR change the simulator's power
    async def cec_tx(self, frm_unregistered: bool, to: int, opcode: int, params: list[int],
                     reply_opcode: int | None, timeout_ms: int) -> dict[str, Any] | None:
        await self._sync()
        before = self.tv_power
        try:
            return await super().cec_tx(frm_unregistered, to, opcode, params, reply_opcode, timeout_ms)
        finally:
            await self._push_power(before, "cec")

    async def ir_tx(self, carrier_hz: int, duty_pct: int, us: list[int]) -> None:
        await self._sync()
        before = self.tv_power
        try:
            await super().ir_tx(carrier_hz, duty_pct, us)
        finally:
            await self._push_power(before, "ir")

    async def status(self) -> dict[str, Any]:
        await self._sync()
        st = await super().status()
        st["mock"]["sim_url"] = self.sim_url
        return st
