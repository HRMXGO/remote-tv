"""End to end with the real web app: hub serves web/, headless Chrome uses the page like a phone.

Stack = simulator + hub (network-only, as on a Mac with the TV over Wi-Fi) + fake LLM.
The node driver (web/dev/e2e_real_hub.mjs) pairs from the console link, taps buttons, uses the
slider, apps grid, inputs, typed commands (Tier 1 and Tier 2), the keyboard sheet and power,
and checks every effect on the simulator. Skipped when node or Chrome is not installed.
"""
from __future__ import annotations

import asyncio
import json
import os
import shutil
import tempfile

import pytest

from _e2e_stack import REPO, free_port, running_stack

pytestmark = pytest.mark.asyncio
CHROME = os.environ.get("CHROME_BIN", "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")


@pytest.mark.skipif(not shutil.which("node") or not os.path.exists(CHROME), reason="needs node and Google Chrome")
async def test_web_app_against_real_hub():
    async with running_stack(with_executor=False) as st:
        st.llm.rules.append(("prime", [("launch_app", {"app": "Prime Video", "content": None}),
                                       ("set_volume", {"level": 25})]))
        out = tempfile.mkdtemp(prefix="rtv-web-e2e-")
        proc = await asyncio.create_subprocess_exec(
            "node", str(REPO / "web" / "dev" / "e2e_real_hub.mjs"), out, st.hub_url, st.pairing["secret"],
            st.sim_url, str(free_port()), stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        stdout, stderr = await asyncio.wait_for(proc.communicate(), 120)
        text = stdout.decode().strip().splitlines()
        assert text, f"no output from the browser driver: {stderr.decode()}"
        res = json.loads(text[-1])
        print(json.dumps(res, indent=1))
        failed = {k: v for k, v in res["steps"].items() if v is False}
        assert not failed and not res["errors"], (
            f"web e2e failed: {res['errors']}\nscreenshots in {out}\nhub log:\n{st.log_text('hub')[-4000:]}")
        assert res["console"] == [], res["console"]
        assert len(st.llm.requests) == 1, "the Tier 2 sentence went to the model exactly once"
        if not os.environ.get("RTV_KEEP_SHOTS"):
            shutil.rmtree(out, ignore_errors=True)
        else:
            print("screenshots:", out)
