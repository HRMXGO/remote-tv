"""python -m sim --port-base 18000 [--pairing auto|manual|deny|timeout] ..."""
from __future__ import annotations

import argparse
import asyncio
import logging

from .server import SamsungSim, SimOptions


def main() -> None:
    p = argparse.ArgumentParser(prog="python -m sim", description="Samsung TV simulator")
    p.add_argument("--port-base", type=int, default=18000)
    p.add_argument("--host", default="127.0.0.1",
                   help="bind address (0.0.0.0 to reach it from a phone/Pi)")
    p.add_argument("--pairing", default="auto", choices=["auto", "manual", "deny", "timeout"])
    p.add_argument("--allow-delay", type=float, default=0.3)
    p.add_argument("--wake-delay", type=float, default=2.0)
    p.add_argument("--rest-linger", type=float, default=0.0,
                   help="seconds REST keeps answering after power-off (real sets: ~60)")
    p.add_argument("--net-standby", type=float, default=0.0,
                   help="seconds REST (standby) and the remote keep answering after power-off; "
                        "KEY_POWER then turns the set on (2020 TU7000: ~120)")
    p.add_argument("--wol-ignored", action="store_true", help="ignore magic packets ('Power On with Mobile' off)")
    p.add_argument("--start-power", default="on", choices=["on", "standby"])
    p.add_argument("--no-tls", action="store_true", help="serve the B+2 remote as plain ws://")
    p.add_argument("--no-upnp", action="store_true")
    p.add_argument("--no-installed-apps", action="store_true",
                   help="do not answer ed.installedApp.get (like newer sets)")
    p.add_argument("--ignore-keys", default="", help="comma list: keys acked but ignored")
    p.add_argument("--key-latency", type=float, default=0.0)
    p.add_argument("-v", "--verbose", action="store_true")
    a = p.parse_args()
    logging.basicConfig(level=logging.INFO if a.verbose else logging.WARNING,
                        format="%(asctime)s %(name)s %(message)s")
    opts = SimOptions(
        port_base=a.port_base, host=a.host, pairing=a.pairing, allow_delay=a.allow_delay,
        wake_delay=a.wake_delay, rest_linger=a.rest_linger, start_power=a.start_power,
        tls=not a.no_tls, upnp=not a.no_upnp, installed_app_list=not a.no_installed_apps,
        ignore_keys=tuple(k for k in a.ignore_keys.split(",") if k), key_latency=a.key_latency,
        net_standby=a.net_standby, wol_ignored=a.wol_ignored)

    async def run() -> None:
        sim = SamsungSim(opts)
        await sim.start()
        ports = sim.ports
        print(f"Samsung sim up on {a.host}: control={ports['control']} rest={ports['rest']} "
              f"ws{'s' if opts.tls else ''}={ports['ws']} upnp={ports['upnp']} "
              f"wol(udp)={ports['wol']} pairing={opts.pairing} power={sim.state.power}",
              flush=True)
        try:
            await asyncio.Event().wait()
        finally:
            await sim.stop()

    try:
        asyncio.run(run())
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
