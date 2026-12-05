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
