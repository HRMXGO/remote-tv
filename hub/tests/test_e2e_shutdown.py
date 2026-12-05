"""Ctrl-C stops the hub promptly even while a paired phone holds its WSS session open.

aiohttp stops reading every connection as soon as shutdown begins, so an open session used to
sit in receive() until the heartbeat gave up on it (30 s + 15 s), and nothing bounded the
remaining steps: a real run hung for 10+ minutes after "stopping…". Real processes: simulator +
hub (`python -m remotetv`, TLS on), the session opened exactly as the web app does.
"""
from __future__ import annotations

import asyncio
import signal
import time

import aiohttp
import pytest

from _e2e_stack import HubWS, pair, running_stack

pytestmark = pytest.mark.asyncio

STOP_WITHIN_S = 6.0


async def test_ctrl_c_with_open_session_stops_promptly():
    async with running_stack(with_executor=False) as st:
        status, creds = await pair(st, secret=st.pairing["secret"])
        assert status == 200, creds
        async with HubWS(st, creds["full_credential"]) as ph:
            assert (await ph.request("ping", {}))[-1]["t"] == "pong"
            hub = st.procs["hub"]
            t0 = time.monotonic()
            hub.send_signal(signal.SIGINT)
            try:
                rc = await asyncio.wait_for(hub.wait(), STOP_WITHIN_S)
            except asyncio.TimeoutError:
                pytest.fail(f"hub still running {STOP_WITHIN_S} s after Ctrl-C with a session open:\n"
                            f"{st.log_text('hub')[-3000:]}")
            took = time.monotonic() - t0
            # the phone was told the hub is going away (1001), not dropped by a heartbeat timeout
            while (msg := await asyncio.wait_for(ph.ws.receive(), 5)).type not in (
                    aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.ERROR):
                pass
            assert msg.type == aiohttp.WSMsgType.CLOSE and msg.data == aiohttp.WSCloseCode.GOING_AWAY, msg
        out = st.log_text("hub")
        assert rc == 0 and "stopping" in out and "did not finish" not in out, (rc, took, out[-3000:])


STUBBORN = """
import asyncio, sys
sys.path.insert(0, {root!r})
from remotetv.__main__ import exit_watchdog

async def stubborn():                       # swallows cancellation: asyncio.run() would wait forever
    while True:
        try:
            await asyncio.sleep(3600)
        except asyncio.CancelledError:
            pass

async def amain():
    asyncio.get_running_loop().create_task(stubborn())
    await asyncio.sleep(0)
    exit_watchdog(0.5)

asyncio.run(amain())
"""


async def test_exit_watchdog_ends_a_shutdown_stuck_on_a_stubborn_task():
    import sys
    from pathlib import Path
    root = str(Path(__file__).resolve().parents[1])
    proc = await asyncio.create_subprocess_exec(
        sys.executable, "-c", STUBBORN.format(root=root),
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
    try:
        out, _ = await asyncio.wait_for(proc.communicate(), 10)
    except asyncio.TimeoutError:
        proc.kill()
        pytest.fail("process stuck in asyncio.run() teardown was not ended by the watchdog")
    assert proc.returncode == 1 and b"exiting now" in out, out
