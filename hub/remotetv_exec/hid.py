"""HID report building (plan 5.6, 8.4). Usage codes in, raw reports out.

Interfaces (configfs gadget, deploy/pi/rtv-gadget-setup.sh):
  kbd      boot keyboard, 8-byte report [mods, 0, k1..k6]      -> /dev/hidg0
  mouse    relative mouse, 4-byte report [buttons, dx, dy, wheel] -> /dev/hidg1
  consumer consumer control, 2-byte report [usage LE16]         -> /dev/hidg2
The executor knows no characters and no Samsung keys: callers send usages.
"""
from __future__ import annotations

IFACES = ("kbd", "mouse", "consumer")

# Report descriptors (written by the gadget setup script; kept here for tests/docs).
KBD_REPORT_DESC = bytes.fromhex(
    "05010906a101050719e029e715002501750195088102950175088103"
    "950575010508190129059102950175039103950675081500256505071900296581"
    "00c0")
MOUSE_REPORT_DESC = bytes.fromhex(
    "05010902a1010901a100050919012903150025019503750181029501750581"
    "0305010930093109381581257f750895038106c0c0")
CONSUMER_REPORT_DESC = bytes.fromhex(
    "050c0901a101150026ff0319002aff037510950181 00c0".replace(" ", ""))

MOD_USAGE_MIN = 0xE0
MOD_USAGE_MAX = 0xE7


def kbd_press(usage: int, mods: int = 0) -> bytes:
    """Keyboard report with one key down. Modifier usages (0xE0-0xE7) become mod bits."""
    if MOD_USAGE_MIN <= usage <= MOD_USAGE_MAX:
        return bytes([mods | (1 << (usage - MOD_USAGE_MIN)), 0, 0, 0, 0, 0, 0, 0])
    return bytes([mods & 0xFF, 0, usage & 0xFF, 0, 0, 0, 0, 0])


KBD_RELEASE = bytes(8)


def consumer_press(usage: int) -> bytes:
    return bytes([usage & 0xFF, (usage >> 8) & 0xFF])


CONSUMER_RELEASE = bytes(2)


def _s8(v: int) -> int:
    return v & 0xFF


def mouse_reports(dx: int, dy: int, wheel: int = 0, buttons: int = 0) -> list[bytes]:
    """Split a move into reports whose components fit in signed 8 bits."""
    out: list[bytes] = []
    while True:
        sx = max(-127, min(127, dx))
        sy = max(-127, min(127, dy))
        sw = max(-127, min(127, wheel))
        out.append(bytes([buttons & 0x07, _s8(sx), _s8(sy), _s8(sw)]))
        dx -= sx
        dy -= sy
        wheel -= sw
        if dx == 0 and dy == 0 and wheel == 0:
            return out
