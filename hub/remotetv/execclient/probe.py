"""Manual executor probe for the morning hardware tests (and the mock).

  python -m remotetv.execclient.probe [--socket PATH] status
  ... key up|KEY_HOME|volume_up [--hold MS]     HID key via the Samsung keyboard map
  ... ir power_on|0xE0E040BF [--repeat N]       samsung32 IR
  ... cec-wake [--ucp] | cec-standby | cec-power | cec-claim
  ... type "hello"                              hid_typing from an empty field
  ... mouse DX DY [--click]
  ... rebind kbd+mouse+consumer|mouse+consumer|none
  ... pairing CODE URL | hdmi dark|blank|off
  ... events                                    print cec + status events until Ctrl-C
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os

from .client import SocketExecutorClient
from .executor_ops import ExecutorOps
from . import keymap


def _default_socket() -> str:
    return "/run/rtv/executor.sock" if os.path.exists("/run/rtv/executor.sock") else "/tmp/rtv-executor.sock"


async def amain(ns: argparse.Namespace) -> int:
    c = SocketExecutorClient(ns.socket)
    ops = ExecutorOps(c)
    try:
        info = await c.hello_info()
        if info is None:
            print(f"executor unreachable at {ns.socket}")
            return 2
        cmd, rest = ns.cmd, ns.args
        out: object
        if cmd == "status":
            out = {"hello": info, "status": (await c.call("status.get", {}))}
        elif cmd == "key":
            out = await (ops.hid_long_press(rest[0], ns.hold) if ns.hold else ops.hid_key(rest[0]))
        elif cmd == "ir":
            if rest[0].lower().startswith("0x"):
                out = await c.call("ir.tx", {"proto": "samsung32", "code": rest[0], "repeat": ns.repeat})
            else:
                out = await ops.ir_key(rest[0], repeat=ns.repeat)
        elif cmd == "cec-claim":
            out = await ops.cec_claim()
        elif cmd == "cec-wake":
            out = await ops.cec_wake(opcode=keymap.CEC_USER_CONTROL_PRESSED if ns.ucp else keymap.CEC_IMAGE_VIEW_ON)
        elif cmd == "cec-standby":
            out = await ops.cec_standby()
        elif cmd == "cec-power":
            out = await ops.cec_power_status()
        elif cmd == "type":
            step, on_tv = await ops.hid_type("", rest[0])
            out = {"step": step, "on_tv": on_tv}
        elif cmd == "mouse":
            out = await ops.hid_mouse(int(rest[0]), int(rest[1]), click=ns.click)
        elif cmd == "rebind":
            out = await c.call("usb.rebind", {"variant": rest[0]}, ttl_ms=5000)
        elif cmd == "pairing":
            out = await ops.show_pairing(rest[0], rest[1])
        elif cmd == "hdmi":
            out = await c.call("hdmi.set", {"mode": rest[0]}, ttl_ms=5000)
        elif cmd == "events":
            c.on_event(lambda ev, d, sub: print(json.dumps({"sub": sub, "ev": ev, "d": d}), flush=True))
            print(await c.subscribe("cec"), await c.subscribe("status"))
            await asyncio.Event().wait()
            return 0
        else:
            print(__doc__)
            return 2
        print(json.dumps(out, default=lambda o: getattr(o, "__dict__", str(o)), indent=2))
        return 0
    finally:
        await c.close()


def main() -> None:
    p = argparse.ArgumentParser(prog="probe", description=__doc__,
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--socket", default=_default_socket())
    p.add_argument("--hold", type=int, default=0)
    p.add_argument("--repeat", type=int, default=0)
    p.add_argument("--ucp", action="store_true")
    p.add_argument("--click", action="store_true")
    p.add_argument("cmd")
    p.add_argument("args", nargs="*")
    ns = p.parse_args()
    try:
        raise SystemExit(asyncio.run(amain(ns)))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
