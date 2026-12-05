"""Helpers for brain-lane tests (not collected)."""
from __future__ import annotations

import asyncio
import os
import sys
from typing import Any

HUB = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if HUB not in sys.path:
    sys.path.insert(0, HUB)

from remotetv.core.config import config_from_dict  # noqa: E402
from remotetv.core.hub import Hub  # noqa: E402

FAST_PROFILE = {
    "key_interval_ms": 0, "hold_repeat_ms": 30,
    "wake": {"evidence_timeout_ms": 1500, "ws_wait_ms": 1500, "ui_ready_ms": 10, "poll_ms": 50},
}


def make_cfg(tmp_path: Any, **over: Any):
    raw: dict[str, Any] = {
        "hub": {"data_dir": str(tmp_path / "data"), "hub_id": "hub_test", "state_poll_s": 0.2},
        "server": {"tls": False, "port": 0},
        "tv": {"driver": "fake"},
        "executor": {"client": "none"},
        "ai": {"planner": "none"},
        "profile": dict(FAST_PROFILE),
        "inputs": [{"port": "HDMI1", "label": "PlayStation", "aliases": ["ps5"], "mechanism": "key"},
                   {"port": "HDMI3", "label": "Cable box", "aliases": [], "mechanism": "source_list"}],
        "apps": [],
    }
    for k, v in over.items():
        if isinstance(v, dict) and isinstance(raw.get(k), dict):
            raw[k] = {**raw[k], **v}
        else:
            raw[k] = v
    return config_from_dict(raw)


async def start_hub(tmp_path: Any, driver: Any = None, planner: Any = None, executor: Any = None,
                    exec_caps: dict[str, Any] | None = None, **over: Any) -> Hub:
    from remotetv.core.fakes import FakeTV
    cfg = make_cfg(tmp_path, **over)
    hub = Hub(cfg, driver=driver or FakeTV(), planner=planner, executor=executor, exec_caps=exec_caps)
    await hub.start()
    await asyncio.sleep(0.05)
    return hub


class Rec:
    """Session that records frames."""

    def __init__(self, device_id: str = "dev_a", name: str = "Phone A", auto_answer: str | None = None,
                 hub: Hub | None = None) -> None:
        self.device_id, self.device_name, self.role = device_id, name, "owner"
        self.frames: list[tuple[str, dict[str, Any], str | None]] = []
        self.auto_answer = auto_answer
        self.hub = hub
        self.event = asyncio.Event()

    async def send(self, t: str, body: dict[str, Any], re: str | None = None) -> None:
        self.frames.append((t, body, re))
        self.event.set()
        if t in ("nl.confirm", "nl.ask") and self.auto_answer is not None and self.hub is not None:
            ans = self.auto_answer
            asyncio.get_running_loop().call_soon(
                lambda: self.hub.coordinator._nl_answer(self, {"prompt_id": body["prompt_id"], "choice": ans}))

    def of(self, t: str) -> list[dict[str, Any]]:
        return [b for (tt, b, _r) in self.frames if tt == t]

    def last(self, t: str) -> dict[str, Any]:
        xs = self.of(t)
        assert xs, f"no {t} in {[f[0] for f in self.frames]}"
        return xs[-1]


_ids = iter(range(1, 10**9))


async def send(hub: Hub, sess: Rec, t: str, body: dict[str, Any] | None = None, mid: str | None = None,
               **env: Any) -> None:
    msg = {"v": 1, "t": t, "id": mid or f"id{next(_ids)}_{t}", "body": body or {}}
    msg.update(env)
    await hub.coordinator.handle(sess, msg)
