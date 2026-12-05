"""Raspberry Pi 4 backend: /dev/hidg*, cec-ctl on /dev/cec0, ir-ctl on /dev/lirc*.

Everything here is [U] until the morning hardware test: command lines follow
v4l-utils documentation, output parsing is defensive. Device paths come from
LinuxConfig so a different wiring needs no code change.
"""
from __future__ import annotations

import asyncio
import contextlib
import errno
import glob
import os
import re
import shutil
import socket
import tempfile
import time
from dataclasses import dataclass
from typing import Any

from ..ir import parse_irctl_receive, to_irctl_file
from ..protocol import (E_CEC_BUSY, E_CEC_NACK, E_INTERNAL, E_IR, E_PRIV, E_UNSUPPORTED,
                        E_USB_DOWN, E_USB_TIMEOUT, ExecError)
from .base import Backend

CEC_NAMED_QUERIES = {
    # opcode -> cec-ctl option that sends it and waits for its reply
    0x8F: "--give-device-power-status",
    0x71: "--give-audio-status",
    0x46: "--give-osd-name",
    0x83: "--give-physical-addr",
    0x9F: "--get-cec-version",
}
POWER_WORDS = {"on": 0x00, "standby": 0x01, "in transition standby to on": 0x02,
               "to-on": 0x02, "in transition on to standby": 0x03, "to-standby": 0x03}


@dataclass
class LinuxConfig:
    hidg: dict[str, str] | None = None          # iface -> device node
    udc_glob: str = "/sys/class/udc/*/state"
    cec_dev: str = "/dev/cec0"
    lirc_tx: str = "/dev/lirc0"
    lirc_rx: str | None = None                  # e.g. /dev/lirc1 with the receiver overlay
    tty: str = "/dev/tty1"
    gadget_sock: str = "/run/rtv/gadget.sock"
    drm_status_glob: str = "/sys/class/drm/card*-HDMI-A-1/status"
    cec_ctl: str = "cec-ctl"
    ir_ctl: str = "ir-ctl"
    usb_poll_s: float = 1.0

    def __post_init__(self) -> None:
        if self.hidg is None:
            self.hidg = {"kbd": "/dev/hidg0", "mouse": "/dev/hidg1", "consumer": "/dev/hidg2"}


async def run(*argv: str, timeout: float = 5.0) -> tuple[int, str, str]:
    proc = await asyncio.create_subprocess_exec(
        *argv, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
    try:
        out, err = await asyncio.wait_for(proc.communicate(), timeout)
    except asyncio.TimeoutError:
        with contextlib.suppress(ProcessLookupError):
            proc.kill()
        await proc.wait()
        return 124, "", "timeout"
    return proc.returncode or 0, out.decode(errors="replace"), err.decode(errors="replace")


def parse_cec_claim(out: str) -> dict[str, Any]:
    la = None
    pa = None
    m = re.search(r"Logical Address\s*:\s*(\d+)", out)
    if m:
        la = int(m.group(1))
    else:
        m = re.search(r"Logical Address Mask\s*:\s*0x([0-9a-fA-F]+)", out)
        mask = int(m.group(1), 16) if m else 0
        if mask:
            la = (mask & -mask).bit_length() - 1
    m = re.search(r"Physical Address\s*:\s*([0-9a-fA-F.]+)", out)
    if m:
        pa = m.group(1)
    return {"la": la, "pa": pa}


def parse_cec_reply(out: str, opcode: int) -> dict[str, Any] | None:
    """Best-effort parse of a cec-ctl query reply into {from, opcode, params}."""
    low = out.lower()
    if "received from" not in low:
        return None
    if opcode == 0x8F:
        m = re.search(r"pwr-state:\s*([a-z\- ]+?)\s*\(0x([0-9a-f]+)\)", low)
        if m:
            return {"from": 0, "opcode": 0x90, "params": [int(m.group(2), 16)]}
    if opcode == 0x71:
        m = re.search(r"aud-mute-status:\s*\w+\s*\(0x([0-9a-f]+)\).*?aud-vol-status:\s*\d+\s*\(0x([0-9a-f]+)\)",
                      low, re.S)
        if m:
            return {"from": 0, "opcode": 0x7A, "params": [(int(m.group(1), 16) << 7) | int(m.group(2), 16)]}
    if opcode == 0x46:
        m = re.search(r"name:\s*(.+)", out)
        if m:
            return {"from": 0, "opcode": 0x47, "params": list(m.group(1).strip().encode()[:14])}
    return {"from": 0, "opcode": None, "params": [], "text": out.strip()[-200:]}


def parse_cec_monitor_line(line: str) -> dict[str, Any] | None:
    """Parse cec-ctl --wait-for-msgs / --monitor lines like
    'Received from TV to all (0 to 15): STANDBY (0x36)'."""
    m = re.search(r"\((\d+) to (\d+)\):\s*([A-Z_]+)\s*\(0x([0-9a-fA-F]{2})\)", line)
    if not m:
        return None
    return {"from": int(m.group(1)), "to": int(m.group(2)), "opcode": int(m.group(4), 16),
            "params": [], "name": m.group(3)}


class LinuxBackend(Backend):
    name = "linux"

    def __init__(self, cfg: LinuxConfig | None = None) -> None:
        super().__init__()
        self.cfg = cfg or LinuxConfig()
        self.fds: dict[str, int] = {}
        self.cec_la: int | None = None
        self.cec_pa: str | None = None
        self.hdmi_mode = "dark"
        self._usb_last: str | None = None
        self._tasks: list[asyncio.Task] = []
        self._started = time.monotonic()

    # ---------- lifecycle
    async def start(self) -> None:
        self._tasks.append(asyncio.create_task(self._usb_poll()))
        if self.caps()["cec"] and shutil.which(self.cfg.cec_ctl):
            self._tasks.append(asyncio.create_task(self._cec_listen()))

    async def stop(self) -> None:
        for t in self._tasks:
            t.cancel()
        for fd in self.fds.values():
            with contextlib.suppress(OSError):
                os.close(fd)
        self.fds.clear()

    def caps(self) -> dict[str, bool]:
        hidg = self.cfg.hidg or {}
        gadget = os.path.exists(self.cfg.gadget_sock)
        return {
            "kbd": bool(glob.glob(self.cfg.udc_glob)) and "kbd" in hidg,
            "mouse": bool(glob.glob(self.cfg.udc_glob)) and "mouse" in hidg,
            "consumer": bool(glob.glob(self.cfg.udc_glob)) and "consumer" in hidg,
            "cec": os.path.exists(self.cfg.cec_dev),
            "ir_tx": os.path.exists(self.cfg.lirc_tx),
            "ir_rx": bool(self.cfg.lirc_rx and os.path.exists(self.cfg.lirc_rx)),
            "wol": False,   # 5.3/5.8: the Pi executor has no network; the brain sends WoL
            "hdmi_out": os.path.exists(self.cfg.tty),
            "usb_rebind": gadget,
        }

    # ---------- USB HID
    def _read_udc(self) -> str:
        for p in glob.glob(self.cfg.udc_glob):
            with contextlib.suppress(OSError):
                with open(p) as f:
                    return f.read().strip()
        return "not attached"

    async def usb_state(self) -> str:
        return self._read_udc()

    async def _usb_poll(self) -> None:
        while True:
            st = self._read_udc()
            if st != self._usb_last:
                if self._usb_last is not None:
                    self.emit("status", "usb.state", {"state": st})
                self._usb_last = st
            await asyncio.sleep(self.cfg.usb_poll_s)

    def _fd(self, iface: str) -> int:
        fd = self.fds.get(iface)
        if fd is None:
            path = (self.cfg.hidg or {}).get(iface)
            if not path:
                raise ExecError(E_UNSUPPORTED, f"no {iface} interface")
            try:
                fd = os.open(path, os.O_WRONLY | os.O_NONBLOCK)
            except FileNotFoundError as e:
                raise ExecError(E_USB_DOWN, f"{path} missing (gadget unbound?)") from e
            except PermissionError as e:
                raise ExecError(E_PRIV, f"no permission on {path}") from e
            self.fds[iface] = fd
        return fd

    def _drop_fd(self, iface: str) -> None:
        fd = self.fds.pop(iface, None)
        if fd is not None:
            with contextlib.suppress(OSError):
                os.close(fd)

    async def hid_write(self, iface: str, report: bytes) -> None:
        st = self._read_udc()
        if st != "configured":
            raise ExecError(E_USB_DOWN, f"udc state {st}")
        deadline = time.monotonic() + 0.1
        while True:
            fd = self._fd(iface)
            try:
                n = os.write(fd, report)
                if n != len(report):
                    raise ExecError(E_USB_TIMEOUT, f"short write {n}")
                return
            except BlockingIOError:
                if time.monotonic() >= deadline:
                    raise ExecError(E_USB_TIMEOUT, "host did not take the report within 100 ms")
                await asyncio.sleep(0.005)
            except OSError as e:
                self._drop_fd(iface)
                if e.errno in (errno.ESHUTDOWN, errno.ENODEV, errno.EPIPE, errno.ENXIO):
                    raise ExecError(E_USB_DOWN, os.strerror(e.errno)) from e
                raise ExecError(E_USB_TIMEOUT, str(e)) from e

    async def _gadget(self, line: str) -> str:
        try:
            r, w = await asyncio.wait_for(asyncio.open_unix_connection(self.cfg.gadget_sock), 2)
        except (OSError, asyncio.TimeoutError) as e:
            raise ExecError(E_PRIV, f"gadget helper unreachable: {e}") from e
        try:
            w.write((line + "\n").encode())
            await w.drain()
            resp = (await asyncio.wait_for(r.readline(), 10)).decode().strip()
        finally:
            w.close()
        if not resp.startswith("ok"):
            raise ExecError(E_PRIV, resp or "gadget helper refused")
        return resp[2:].strip()

    async def usb_rebind(self, variant: str) -> str:
        for iface in list(self.fds):
            self._drop_fd(iface)
        await self._gadget(f"bind {variant}" if variant != "none" else "unbind")
        for _ in range(40):              # nodes reappear after re-enumeration (~1-2 s [U])
            st = self._read_udc()
            if variant == "none" or st == "configured":
                break
            await asyncio.sleep(0.1)
        return self._read_udc()

    # ---------- CEC (via cec-ctl)
    async def _cec(self, *args: str, timeout: float = 5.0) -> str:
        rc, out, err = await run(self.cfg.cec_ctl, "-d", self.cfg.cec_dev, *args, timeout=timeout)
        text = out + err
        low = text.lower()
        if "nack" in low:
            raise ExecError(E_CEC_NACK, text.strip()[-200:])
        if "arb" in low and "lost" in low:
            raise ExecError(E_CEC_BUSY, text.strip()[-200:])
        if rc == 124:
            raise ExecError(E_CEC_BUSY, "cec-ctl timed out")
        if rc != 0:
            raise ExecError(E_INTERNAL, f"cec-ctl rc={rc}: {text.strip()[-200:]}")
        return text

    async def cec_claim(self, type_: str, osd_name: str) -> dict[str, Any]:
        out = await self._cec("--playback", "--osd-name", osd_name)
        r = parse_cec_claim(out)
        self.cec_la, self.cec_pa = r["la"], r["pa"]
        if self.cec_la == 15:
            self.cec_la = None
        self.emit("cec", "cec.state", {"configured": self.cec_la is not None, "la": self.cec_la,
                                       "pa": self.cec_pa, "hpd": None})
        return {"la": self.cec_la, "pa": self.cec_pa}

    async def cec_release(self) -> None:
        await self._cec("--clear")
        self.cec_la = None
        self.emit("cec", "cec.state", {"configured": False, "la": None, "pa": self.cec_pa, "hpd": None})

    async def cec_tx(self, frm_unregistered: bool, to: int, opcode: int, params: list[int],
                     reply_opcode: int | None, timeout_ms: int) -> dict[str, Any] | None:
        tmo = timeout_ms / 1000 + 2
        if reply_opcode is not None and opcode in CEC_NAMED_QUERIES and not params:
            out = await self._cec("-t", str(to), CEC_NAMED_QUERIES[opcode], timeout=tmo)
            return parse_cec_reply(out, opcode)
        if opcode == 0x04 and not params:
            await self._cec("-t", str(to), "--image-view-on", timeout=tmo)
            return None
        cmd = f"cmd=0x{opcode:02x}"
        if params:
            cmd += ",payload=" + ":".join(f"0x{p:02x}" for p in params)
        await self._cec("-t", str(to), "--custom-command", cmd, timeout=tmo)
        return None   # generic replies arrive as cec.rx events [U]

    async def _cec_listen(self) -> None:
        while True:
            try:
                proc = await asyncio.create_subprocess_exec(
                    self.cfg.cec_ctl, "-d", self.cfg.cec_dev, "--wait-for-msgs",
                    stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
                assert proc.stdout
                async for raw in proc.stdout:
                    ev = parse_cec_monitor_line(raw.decode(errors="replace"))
                    if ev:
                        self.emit("cec", "cec.rx", ev)
                await proc.wait()
            except asyncio.CancelledError:
                with contextlib.suppress(Exception):
                    proc.kill()
                raise
            except Exception:
                pass
            await asyncio.sleep(2)

    # ---------- IR (via ir-ctl)
    async def ir_tx(self, carrier_hz: int, duty_pct: int, us: list[int]) -> None:
        with tempfile.NamedTemporaryFile("w", suffix=".ir", delete=False) as f:
            f.write(to_irctl_file(us))
            path = f.name
        try:
            rc, out, err = await run(self.cfg.ir_ctl, "-d", self.cfg.lirc_tx,
                                     f"--carrier={carrier_hz}", f"--duty-cycle={duty_pct}",
                                     f"--send={path}", timeout=5)
        finally:
            with contextlib.suppress(OSError):
                os.unlink(path)
        if rc != 0:
            raise ExecError(E_IR, (err or out).strip()[-200:] or f"ir-ctl rc={rc}")

    async def ir_learn(self, timeout_ms: int) -> list[int]:
        if not self.cfg.lirc_rx:
            raise ExecError(E_UNSUPPORTED, "no IR receiver configured")
        rc, out, err = await run(self.cfg.ir_ctl, "-d", self.cfg.lirc_rx, "--receive", "--one-shot",
                                 timeout=timeout_ms / 1000)
        if rc == 124:
            return []
        if rc != 0:
            raise ExecError(E_IR, (err or out).strip()[-200:])
        return parse_irctl_receive(out)

    async def wol_tx(self, mac: str, count: int, interval_ms: int) -> None:
        raise ExecError(E_UNSUPPORTED, "the Pi executor has no network (5.8)")

    # ---------- HDMI output
    def _tty_write(self, s: str) -> None:
        try:
            with open(self.cfg.tty, "w") as f:
                f.write(s)
        except PermissionError as e:
            raise ExecError(E_PRIV, f"no permission on {self.cfg.tty}") from e
        except OSError as e:
            raise ExecError(E_INTERNAL, str(e)) from e

    async def hdmi_set(self, mode: str) -> str:
        if mode == "off":
            await self._gadget("hdmi off")
        else:
            if self.hdmi_mode == "off":
                await self._gadget("hdmi on")
            if mode in ("dark", "pairing"):
                self._tty_write("\033[2J\033[H\033[?25l\033[9;0]")   # clear, hide cursor, no blank timer
            elif mode == "blank":
                self._tty_write("\033[2J\033[H\033[?25l\033[9;1]")   # blank after 1 minute
        self.hdmi_mode = mode
        return mode

    async def hdmi_show(self, title: str, code: str, qr_text: str) -> None:
        if self.hdmi_mode == "off":
            await self._gadget("hdmi on")
        lines = ["", f"  {title}", "", f"  Pairing code:  {code}", ""]
        lines.extend("  " + row for row in render_qr(qr_text))
        self._tty_write("\033[2J\033[H\033[?25l" + "\n".join(lines) + "\n")
        self.hdmi_mode = "pairing"

    async def status(self) -> dict[str, Any]:
        temp = None
        with contextlib.suppress(OSError, ValueError):
            with open("/sys/class/thermal/thermal_zone0/temp") as f:
                temp = int(f.read().strip()) / 1000
        throttled = None
        if shutil.which("vcgencmd"):
            rc, out, _ = await run("vcgencmd", "get_throttled", timeout=2)
            m = re.search(r"throttled=(0x[0-9a-fA-F]+)", out)
            throttled = m.group(1) if m else None
        hpd = None
        for p in glob.glob(self.cfg.drm_status_glob):
            with contextlib.suppress(OSError):
                with open(p) as f:
                    hpd = f.read().strip() == "connected"
        uptime = None
        with contextlib.suppress(OSError, ValueError):
            with open("/proc/uptime") as f:
                uptime = int(float(f.read().split()[0]))
        return {
            "usb": {"state": self._read_udc(), "variant": None},
            "cec": {"la": self.cec_la, "pa": self.cec_pa},
            "hdmi": {"hpd": hpd, "mode": self.hdmi_mode},
            "ir": {"tx": os.path.exists(self.cfg.lirc_tx),
                   "rx": bool(self.cfg.lirc_rx and os.path.exists(self.cfg.lirc_rx))},
            "temp_c": temp,
            "throttled": throttled,
            "uptime_s": uptime,
            "host": socket.gethostname(),
        }


def render_qr(text: str) -> list[str]:
    """QR as block characters if `segno` is installed; otherwise nothing (code shown as text)."""
    if not text:
        return []
    try:
        import segno  # type: ignore
    except ImportError:
        return [f"(open: {text})"]
    q = segno.make(text, error="m")
    m = [list(row) for row in q.matrix_iter(scale=1, border=2)]
    out = []
    for y in range(0, len(m), 2):
        top = m[y]
        bot = m[y + 1] if y + 1 < len(m) else [0] * len(top)
        out.append("".join(
            "█" if (not t and not b) else "▀" if not t else "▄" if not b else " "
            for t, b in zip(top, bot)))
    return out
