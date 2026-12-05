import os
import sys
from pathlib import Path

import pytest
import pytest_asyncio

sys.path.insert(0, str(Path(__file__).resolve().parent))
from rtvexec import Conn, Target  # noqa: E402


@pytest.fixture
def target() -> Target:
    return Target.from_env()


@pytest_asyncio.fixture
async def conn(target):
    c = await Conn(target).open()
    # Start each test from a clean executor: nothing queued, no key down.
    await c.call("flush")
    yield c
    await c.close()


@pytest_asyncio.fixture
async def feat(conn):
    """What this executor offers beyond the base contract."""
    trace = (await conn.call("sys.trace", {"clear": True})).get("ok", False)
    sim = (await conn.call("sim.state")).get("ok", False)
    sysops = (await conn.call("sys.caps")).get("ok", False)
    if sim:
        await conn.call("sim.set", {"usb": "configured", "hid_timeout": False, "hid_fail_after": -1,
                                    "ir_fail": False})
    return {"trace": trace, "sim": sim, "sys": sysops, "caps": conn.hello["caps"],
            "limits": conn.hello["limits"], "remote": conn.target.kind != "unix",
            "auth": bool(conn.hello.get("auth"))}


def pytest_report_header(config):
    t = Target.from_env()
    return f"executor target: {t.url} (pin={'yes' if t.pin else 'no'}, kid={t.kid or '-'})"
