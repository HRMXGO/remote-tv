#!/usr/bin/env python3
"""rtv-gadgetd: the narrow root helper for the USB gadget and HDMI connector (plan 5.3).

Listens on /run/rtv/gadget.sock (0660, group rtv-exec), checks the caller's uid from
SO_PEERCRED (root or rtv-exec only) and accepts one line with a fixed verb:
  bind <kbd+mouse+consumer|mouse+consumer|none>   unbind   status   hdmi on   hdmi off
Replies one line: "ok <state>" or "err <reason>". No paths, no descriptors, no free text.
Stdlib only; installed to /usr/local/sbin by install.sh.
"""
from __future__ import annotations

import glob
import grp
import os
import pwd
import socket
import struct
import sys

GADGET = os.environ.get("RTV_GADGET_ROOT", "/sys/kernel/config/usb_gadget/rtv")
UDC_CLASS = os.environ.get("RTV_UDC_CLASS", "/sys/class/udc")
DRM_GLOB = os.environ.get("RTV_DRM_GLOB", "/sys/class/drm/card*-HDMI-A-1/status")
SOCK = os.environ.get("RTV_GADGET_SOCK", "/run/rtv/gadget.sock")
ALLOWED_USER = os.environ.get("RTV_GADGET_USER", "rtv-exec")
VARIANTS = {"kbd+mouse+consumer": ["kbd", "mouse", "consumer"],
            "mouse+consumer": ["mouse", "consumer"], "none": []}


def _read(p: str) -> str:
    try:
        with open(p) as f:
            return f.read().strip()
    except OSError:
        return ""


def _write(p: str, v: str) -> None:
    with open(p, "w") as f:
        f.write(v + "\n")


def udc_name() -> str:
    names = sorted(os.listdir(UDC_CLASS)) if os.path.isdir(UDC_CLASS) else []
    return names[0] if names else ""


def state() -> str:
    udc = _read(f"{GADGET}/UDC")
    if not udc:
        return "unbound"
    links = sorted(n[4:] for n in os.listdir(f"{GADGET}/configs/c.1") if n.startswith("hid."))
    st = _read(f"{UDC_CLASS}/{udc}/state") or "unknown"
    return f"{'+'.join(links) or 'none'} {st}"


def unbind() -> None:
    if _read(f"{GADGET}/UDC"):
        _write(f"{GADGET}/UDC", "")


def bind(variant: str) -> None:
    funcs = VARIANTS[variant]
    unbind()
    cfg = f"{GADGET}/configs/c.1"
    for n in os.listdir(cfg):
        if n.startswith("hid.") and os.path.islink(f"{cfg}/{n}"):
            os.unlink(f"{cfg}/{n}")
    for f in funcs:
        os.symlink(f"{GADGET}/functions/hid.{f}", f"{cfg}/hid.{f}")
    if funcs:
        udc = udc_name()
        if not udc:
            raise RuntimeError("no UDC")
        _write(f"{GADGET}/UDC", udc)


def hdmi(on: bool) -> None:
    paths = glob.glob(DRM_GLOB)
    if not paths:
        raise RuntimeError("no HDMI connector")
    for p in paths:
        _write(p, "detect" if on else "off")


def handle(line: str) -> str:
    parts = line.strip().split()
    try:
        if parts == ["status"]:
            return "ok " + state()
        if parts == ["unbind"]:
            unbind()
            return "ok " + state()
        if len(parts) == 2 and parts[0] == "bind" and parts[1] in VARIANTS:
            bind(parts[1])
            return "ok " + state()
        if len(parts) == 2 and parts[0] == "hdmi" and parts[1] in ("on", "off"):
            hdmi(parts[1] == "on")
            return "ok hdmi " + parts[1]
    except (OSError, RuntimeError) as e:
        return f"err {e}"
    return "err bad verb"


def allowed_uids() -> set[int]:
    uids = {0}
    try:
        uids.add(pwd.getpwnam(ALLOWED_USER).pw_uid)
    except KeyError:
        pass
    return uids


def serve() -> None:
    try:
        os.unlink(SOCK)
    except FileNotFoundError:
        pass
    os.makedirs(os.path.dirname(SOCK), exist_ok=True)
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.bind(SOCK)
    os.chmod(SOCK, 0o660)
    try:
        os.chown(SOCK, 0, grp.getgrnam(ALLOWED_USER).gr_gid)
    except KeyError:
        pass
    s.listen(4)
    ok_uids = allowed_uids()
    print(f"rtv-gadgetd listening on {SOCK}", flush=True)
    while True:
        c, _ = s.accept()
        with c:
            c.settimeout(5)
            try:
                creds = c.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
                _pid, uid, _gid = struct.unpack("3i", creds)
                if uid not in ok_uids:
                    c.sendall(b"err not allowed\n")
                    continue
                data = b""
                while not data.endswith(b"\n") and len(data) < 128:
                    chunk = c.recv(128)
                    if not chunk:
                        break
                    data += chunk
                c.sendall((handle(data.decode(errors="replace")) + "\n").encode())
            except (OSError, ValueError) as e:
                try:
                    c.sendall(f"err {e}\n".encode())
                except OSError:
                    pass


if __name__ == "__main__":
    if len(sys.argv) > 1:          # one-shot for manual use: rtv-gadgetd.py status
        print(handle(" ".join(sys.argv[1:])))
    else:
        serve()
