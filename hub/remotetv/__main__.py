"""Run the hub: python -m remotetv --config config.toml [--fake-tv] [--no-tls] [--pair]"""
from __future__ import annotations

import argparse
import asyncio
import logging
import os
import signal
import sys
import threading
from typing import Awaitable

from aiohttp import web

from .api.server import HubServer
from .api.tls import ensure_cert, primary_ip, ssl_context
from .core.config import Config, load_config
from .core.hub import Hub

HTTP_GRACE_S = 2.0     # at shutdown, in-flight HTTP requests get this long to finish, then are cancelled
STOP_STEP_S = 5.0      # each shutdown step (web server, hub); a stuck one is abandoned, not waited on
EXIT_DEADLINE_S = 15.0  # after Ctrl-C the process exits by then, whatever is still running


def exit_watchdog(deadline_s: float = EXIT_DEADLINE_S) -> threading.Timer:
    """Last resort once stopping: asyncio.run() still cancels and awaits every leftover task, and a
    task that swallows cancellation would hang the exit forever. A daemon timer ends the process."""
    def force() -> None:
        print(f"  shutdown still running after {deadline_s:g} s; exiting now", flush=True)
        os._exit(1)
    t = threading.Timer(deadline_s, force)
    t.daemon = True
    t.start()
    return t


async def bounded(what: str, step: Awaitable[None], timeout: float = STOP_STEP_S) -> None:
    """Run one shutdown step for at most `timeout` s, even if it ignores cancellation."""
    task = asyncio.ensure_future(step)
    done, _ = await asyncio.wait({task}, timeout=timeout)
    if not done:
        task.cancel()
        print(f"  {what} did not finish in {timeout:g} s; stopping anyway", flush=True)
    elif not task.cancelled() and task.exception() is not None:
        logging.getLogger("remotetv").warning("%s failed while stopping: %r", what, task.exception())


def parse(argv: list[str] | None = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(prog="remotetv", description="Remote TV hub (brain)")
    ap.add_argument("--config", "-c", help="path to config.toml (see config.example.toml)")
    ap.add_argument("--fake-tv", action="store_true", help="use the in-memory TV stand-in (no TV needed)")
    ap.add_argument("--no-tls", action="store_true", help="serve plain HTTP (development only)")
    ap.add_argument("--pair", action="store_true", help="open a 5-minute pairing window at start")
    ap.add_argument("--port", type=int, help="override [server] port")
    ap.add_argument("--tv-host", help="override [tv] host")
    ap.add_argument("--no-planner", action="store_true", help="disable Tier 2 (LLM)")
    ap.add_argument("--log", default="INFO", help="log level")
    return ap.parse_args(argv)


async def amain(args: argparse.Namespace) -> None:
    cfg: Config = load_config(args.config)
    if args.no_tls:
        cfg.tls = False
    if args.port:
        cfg.port = args.port
    if args.tv_host:
        cfg.tv["host"] = args.tv_host
    if args.no_planner:
        cfg.ai["planner"] = "none"
    if cfg.web_root is None or not cfg.web_root.is_dir():
        from pathlib import Path
        guess = Path(__file__).resolve().parents[2] / "web"     # <repo>/web next to <repo>/hub
        if cfg.web_root is not None:
            logging.getLogger("remotetv").warning("web_root %s not found; using %s", cfg.web_root, guess)
        cfg.web_root = guess if guess.is_dir() else None
    hub = Hub(cfg, fake_tv=args.fake_tv)
    await hub.start()
    cert_path = ssl_ctx = None
    if cfg.tls:
        cert_path, key_path = ensure_cert(cfg.data_dir, hub.identity["hub_id"])
        ssl_ctx = ssl_context(cert_path, key_path)
    server = HubServer(hub, cert_path=cert_path)
    app = server.build_app()
    runner = web.AppRunner(app, access_log=None, shutdown_timeout=HTTP_GRACE_S)
    await runner.setup()
    site = web.TCPSite(runner, cfg.bind, cfg.port, ssl_context=ssl_ctx)
    await site.start()
    scheme = "https" if cfg.tls else "http"
    print(f"Remote TV hub {hub.identity['hub_id']} listening on {scheme}://{primary_ip()}:{cfg.port}/  "
          f"components={hub.components}", flush=True)
    for line in hub.component_report():
        print("  " + line, flush=True)
    if args.pair or not server.devices.has_owner():
        server.open_pairing()
    else:
        print("Type 'pair' + Enter here (or send SIGUSR1) to pair another phone.", flush=True)
    print("Type 'tv' + Enter here to ask the TV for permission again.", flush=True)
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set)
        except (NotImplementedError, RuntimeError):
            pass
    try:
        loop.add_signal_handler(signal.SIGUSR1, server.open_pairing)
        loop.add_signal_handler(signal.SIGUSR2, lambda: loop.create_task(hub.pair_tv()))   # ask the TV again
    except (NotImplementedError, RuntimeError, AttributeError):
        pass
    if sys.stdin and sys.stdin.isatty():
        def on_stdin() -> None:
            line = sys.stdin.readline()
            if not line:
                loop.remove_reader(sys.stdin)
            elif line.strip().lower() == "pair":
                server.open_pairing()
            elif line.strip().lower() == "tv":
                loop.create_task(hub.pair_tv())
        try:
            loop.add_reader(sys.stdin, on_stdin)
        except (NotImplementedError, RuntimeError, ValueError):
            pass
    await stop.wait()
    print("stopping…", flush=True)
    exit_watchdog()
    await bounded("web server", runner.cleanup())     # closes open sessions (HubServer.close_sessions)
    await bounded("hub", hub.stop())


def main(argv: list[str] | None = None) -> None:
    args = parse(argv)
    logging.basicConfig(level=getattr(logging, args.log.upper(), logging.INFO),
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    try:
        asyncio.run(amain(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
