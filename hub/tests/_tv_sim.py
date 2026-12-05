"""Shared helpers for the tv lane tests (not collected: leading underscore).
Other lanes may import it too: `from _tv_sim import sim_and_driver`."""
from __future__ import annotations

import os
import random
import socket
import sys
from contextlib import asynccontextmanager

HUB = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROOT = os.path.dirname(HUB)
for p in (HUB, ROOT):
    if p not in sys.path:
        sys.path.insert(0, p)

from remotetv.tv import SamsungConfig, SamsungTVDriver, TokenStore  # noqa: E402
from sim import SamsungSim, SimOptions  # noqa: E402

OFFSETS = (0, 1, 2, 9, 197)


def _free(base: int) -> bool:
    for off in OFFSETS:
        kind = socket.SOCK_DGRAM if off == 9 else socket.SOCK_STREAM
        s = socket.socket(socket.AF_INET, kind)
        try:
            s.bind(("127.0.0.1", base + off))
        except OSError:
            return False
        finally:
            s.close()
    return True


def free_port_base() -> int:
    for _ in range(200):
        base = random.randrange(20000, 60000, 250)
        if _free(base):
            return base
    raise RuntimeError("no free port base")


FAST = dict(key_interval_ms=20, prompt_detect_s=0.5, allow_timeout_s=3.0, connect_timeout_s=2.0,
            reconnect_backoff_s=(0.1, 0.2), sleep_poll_s=0.3, launch_verify_s=2.0,
            installed_apps_timeout_s=0.5, text_commit_wait_s=0.3)


@asynccontextmanager
async def sim_and_driver(sim_kw: dict | None = None, cfg_kw: dict | None = None,
                         token_path: str | None = None, pair: bool = True):
    base = free_port_base()
    opts = dict(port_base=base, wake_delay=0.2, allow_delay=0.05)
    opts.update(sim_kw or {})
    sim = SamsungSim(SimOptions(**opts))
    await sim.start()
    kw = dict(FAST)
    kw.update(cfg_kw or {})
    drv = SamsungTVDriver(SamsungConfig.for_sim(base, **kw), TokenStore(token_path))
    try:
        if pair:
            await drv.connect()
        yield sim, drv
    finally:
        await drv.close()
        await sim.stop()
