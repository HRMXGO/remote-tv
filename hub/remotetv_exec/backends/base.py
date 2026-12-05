"""Hardware backend interface. The server enforces protocol rules (queues, TTL,
rate caps, CEC safety); backends only touch devices. Errors: raise ExecError."""
from __future__ import annotations

from typing import Any, Callable

EventSink = Callable[[str, str, dict[str, Any]], None]   # (kind "cec"|"status", ev, d)


class Backend:
    name = "base"

    def __init__(self) -> None:
        self._sink: EventSink | None = None

    def set_event_sink(self, sink: EventSink) -> None:
        self._sink = sink

    def emit(self, kind: str, ev: str, d: dict[str, Any]) -> None:
        if self._sink:
            self._sink(kind, ev, d)

    async def start(self) -> None: ...
    async def stop(self) -> None: ...

    def caps(self) -> dict[str, bool]:
        raise NotImplementedError

    # USB HID
    async def usb_state(self) -> str: ...
    async def hid_write(self, iface: str, report: bytes) -> None: ...
    async def usb_rebind(self, variant: str) -> str: ...

    # CEC
    async def cec_claim(self, type_: str, osd_name: str) -> dict[str, Any]: ...
    async def cec_release(self) -> None: ...
    async def cec_tx(self, frm_unregistered: bool, to: int, opcode: int, params: list[int],
                     reply_opcode: int | None, timeout_ms: int) -> dict[str, Any] | None: ...

    # IR
    async def ir_tx(self, carrier_hz: int, duty_pct: int, us: list[int]) -> None: ...
    async def ir_learn(self, timeout_ms: int) -> list[int]: ...

    # Network (only where the executor has a network, topology P)
    async def wol_tx(self, mac: str, count: int, interval_ms: int) -> None: ...

    # HDMI output
    async def hdmi_set(self, mode: str) -> str: ...
    async def hdmi_show(self, title: str, code: str, qr_text: str) -> None: ...

    async def status(self) -> dict[str, Any]: ...
