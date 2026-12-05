"""Manual TV driver CLI for the morning's physical tests (and against the sim).

  cd hub && .venv/bin/python -m remotetv.tv --host 192.168.1.50 info
  .venv/bin/python -m remotetv.tv --host 192.168.1.50 pair          # press Allow on the TV
  .venv/bin/python -m remotetv.tv --host ... key KEY_VOLUP [KEY_MUTE ...]
  .venv/bin/python -m remotetv.tv --host ... apps | launch 111299001912 | volume [N] | mute on|off|toggle
  .venv/bin/python -m remotetv.tv --host ... text "hello" [--submit] | state | wol --mac AA:BB:..
  .venv/bin/python -m remotetv.tv --host ... keytest  # S1 step 4: sends each key, you mark seen/not
  .venv/bin/python -m remotetv.tv --sim 18000 ...      # against `python -m sim --port-base 18000`
"""
from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import sys

from . import SamsungConfig, SamsungTVDriver, TokenStore

KEYTEST = ["KEY_VOLUP", "KEY_VOLDOWN", "KEY_MUTE", "KEY_MUTE", "KEY_HOME", "KEY_RETURN",
           "KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT", "KEY_ENTER", "KEY_MENU", "KEY_TOOLS",
           "KEY_PLAY", "KEY_PAUSE", "KEY_CHUP", "KEY_CHDOWN", "KEY_SOURCE", "KEY_HDMI",
           "KEY_HDMI1", "KEY_HDMI2", "KEY_HDMI3", "KEY_HDMI4"]


def _print(obj) -> None:
    if hasattr(obj, "__dataclass_fields__"):
        import dataclasses
        obj = dataclasses.asdict(obj)
    print(json.dumps(obj, indent=1, default=str))


async def run(a: argparse.Namespace) -> int:
    if a.sim is not None:
        cfg = SamsungConfig.for_sim(a.sim, host=a.host or "127.0.0.1")
    else:
        if not a.host:
            print("--host is required (or --sim PORT_BASE)", file=sys.stderr)
            return 2
        cfg = SamsungConfig(host=a.host)
    if a.mac:
        cfg.mac_wireless = a.mac
    if a.key_interval_ms:
        cfg.key_interval_ms = a.key_interval_ms
    drv = SamsungTVDriver(cfg, TokenStore(a.token_file))
    drv.add_listener(lambda ev, d: print(f"  [event] {ev} {json.dumps(d)[:200]}")
                     if a.events or ev == "conn_state" else None)
    try:
        c = a.cmd
        if c == "info":
            _print(await drv.device_info())
        elif c == "pair":
            print("Connecting; if the TV asks, press Allow ...")
            st = await drv.pair()
            print("state:", st, "| token stored:", drv.paired, "| file:", a.token_file)
            return 0 if st == "connected" else 1
        elif c == "key":
            for k in a.args:
                _print(await drv.send_key(k))
        elif c == "keytest":
            await drv.connect()
            for k in KEYTEST:
                input(f"Press Enter to send {k} ...")
                r = await drv.send_key(k)
                seen = input(f"  {r.status.value}. Seen on TV? [y/n] ")
                print(f"RESULT {k} {r.status.value} seen={seen.strip().lower() == 'y'}")
        elif c == "apps":
            for app in await drv.list_apps(refresh=True):
                print(f"{app.app_id:24} {app.name}")
        elif c == "launch":
            _print(await drv.launch_app(a.args[0]))
        elif c == "volume":
            if a.args:
                _print(await drv.set_volume(int(a.args[0])))
            else:
                print("volume:", await drv.get_volume(), "muted:", await drv.get_mute())
        elif c == "mute":
            v = (a.args or ["toggle"])[0]
            _print(await drv.set_mute(None if v == "toggle" else v == "on"))
        elif c == "text":
            _print(await drv.send_text(" ".join(a.args), submit=a.submit))
        elif c == "pointer":
            _print(await drv.move_pointer(int(a.args[0]), int(a.args[1])))
        elif c == "state":
            _print(await drv.get_state())
        elif c == "wol":
            _print(await drv.wake_on_lan())
            st = await drv.wait_until_on(a.wait)
            _print(st)
        elif c == "watch":
            await drv.connect()
            a.events = True
            print("Watching TV events; Ctrl-C to stop")
            await asyncio.Event().wait()
        else:
            print("unknown command", c, file=sys.stderr)
            return 2
        return 0
    finally:
        await drv.close()


def main() -> None:
    p = argparse.ArgumentParser(prog="python -m remotetv.tv", description=__doc__,
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--host")
    p.add_argument("--sim", type=int, metavar="PORT_BASE")
    p.add_argument("--token-file", default=os.path.expanduser("~/.remotetv/tv_tokens.json"))
    p.add_argument("--mac", help="TV MAC for wol")
    p.add_argument("--key-interval-ms", type=int)
    p.add_argument("--submit", action="store_true")
    p.add_argument("--wait", type=float, default=15.0)
    p.add_argument("--events", action="store_true")
    p.add_argument("-v", "--verbose", action="store_true")
    p.add_argument("cmd", choices=["info", "pair", "key", "keytest", "apps", "launch", "volume",
                                   "mute", "text", "pointer", "state", "wol", "watch"])
    p.add_argument("args", nargs="*")
    a = p.parse_args()
    logging.basicConfig(level=logging.INFO if a.verbose else logging.WARNING)
    try:
        sys.exit(asyncio.run(run(a)))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
