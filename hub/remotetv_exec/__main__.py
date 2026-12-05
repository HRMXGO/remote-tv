"""Executor daemon entry point.

  python -m remotetv_exec --mock                       # Mac/dev, socket /tmp/rtv-executor.sock
  python -m remotetv_exec --backend linux --socket /run/rtv/executor.sock --group rtv-ipc
"""
from __future__ import annotations

import argparse
import asyncio
import contextlib
import logging
import signal

from .server import ExecutorServer, Limits

DEFAULT_SOCKET_DEV = "/tmp/rtv-executor.sock"
DEFAULT_SOCKET_PI = "/run/rtv/executor.sock"


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="remotetv_exec", description="Remote TV executor daemon (plan 8.4)")
    p.add_argument("--mock", action="store_true", help="in-memory backend (same as --backend mock)")
    p.add_argument("--backend", choices=("mock", "linux"), default=None)
    p.add_argument("--socket", default=None, help="Unix socket path")
    p.add_argument("--group", default=None, help="group for the socket (Pi: rtv-ipc)")
    p.add_argument("--mode", default="0660", help="socket mode, octal")
    p.add_argument("--mock-tv-power", default="standby", choices=("on", "standby"))
    p.add_argument("--mock-log", default=None, help="append mock TV-side actions as JSON lines")
    p.add_argument("--mock-wol", action="store_true", help="mock executor advertises wol (topology P)")
    p.add_argument("--mock-sim", default=None, metavar="URL",
                   help="drive the Samsung simulator's control API (e.g. http://127.0.0.1:18000) so CEC, "
                        "IR and USB keys reach the same simulated TV as the hub's network driver")
    p.add_argument("--hidg-kbd", default="/dev/hidg0")
    p.add_argument("--hidg-mouse", default="/dev/hidg1")
    p.add_argument("--hidg-consumer", default="/dev/hidg2")
    p.add_argument("--cec-dev", default="/dev/cec0")
    p.add_argument("--lirc-tx", default="/dev/lirc0")
    p.add_argument("--lirc-rx", default=None)
    p.add_argument("--gadget-sock", default="/run/rtv/gadget.sock")
    p.add_argument("--max-key-hz", type=int, default=25)
    p.add_argument("--max-hold-ms", type=int, default=5000)
    p.add_argument("--cec-allow", action="append", default=[],
                   help="allow an opcode denied by default (0x82 Active Source, 0x85 Request Active Source)")
    p.add_argument("-v", "--verbose", action="store_true")
    return p


def make_backend(ns: argparse.Namespace):
    kind = "mock" if ns.mock else (ns.backend or "linux")
    if kind == "mock":
        from .backends.mock import MockBackend
        if ns.mock_sim:
            from .backends.simbridge import SimBridgeBackend
            b = SimBridgeBackend(ns.mock_sim, tv_power=ns.mock_tv_power, log_path=ns.mock_log)
        else:
            b = MockBackend(tv_power=ns.mock_tv_power, log_path=ns.mock_log)
        b.wol = ns.mock_wol
        return b
    from .backends.linux import LinuxBackend, LinuxConfig
    return LinuxBackend(LinuxConfig(
        hidg={"kbd": ns.hidg_kbd, "mouse": ns.hidg_mouse, "consumer": ns.hidg_consumer},
        cec_dev=ns.cec_dev, lirc_tx=ns.lirc_tx, lirc_rx=ns.lirc_rx, gadget_sock=ns.gadget_sock))


async def amain(ns: argparse.Namespace) -> None:
    backend = make_backend(ns)
    sock = ns.socket or (DEFAULT_SOCKET_DEV if backend.name.startswith("mock") else DEFAULT_SOCKET_PI)
    srv = ExecutorServer(backend, limits=Limits(max_key_hz=ns.max_key_hz, max_hold_ms=ns.max_hold_ms),
                         cec_allow={int(x, 0) for x in ns.cec_allow})
    await srv.start()
    await srv.serve_unix(sock, mode=int(ns.mode, 8), group=ns.group)
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        with contextlib.suppress(NotImplementedError):
            loop.add_signal_handler(sig, stop.set)
    print(f"remotetv_exec: backend={backend.name} socket={sock}", flush=True)
    await stop.wait()
    await srv.close()


def main(argv: list[str] | None = None) -> None:
    ns = build_parser().parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if ns.verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    asyncio.run(amain(ns))


if __name__ == "__main__":
    main()
