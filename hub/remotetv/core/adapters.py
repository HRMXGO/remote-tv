"""Load other lanes' components through the shared interfaces, with stand-ins when absent.

Spec strings in config: "auto" (look in the lane's package), "fake"/"none", or "module:attr".
Expected factories (see docs/impl/CONTRACT_CHANGES.md):
  remotetv.tv.create_driver(cfg: dict) -> TVDriver
  remotetv.ai.create_planner(cfg: dict) -> Planner
  remotetv.execclient.create_executor_client(cfg: dict) -> ExecutorClient
"""
from __future__ import annotations

import asyncio
import importlib
import inspect
import logging
from typing import Any

log = logging.getLogger(__name__)

_CANDIDATES = {
    "tv": ("remotetv.tv", ["make_driver", "create_driver", "build_driver", "SamsungTV", "SamsungDriver",
                           "SamsungTVDriver", "Driver"]),
    "ai": ("remotetv.ai", ["build_planner", "create_planner", "make_planner", "LLMPlanner", "Planner"]),
    "exec": ("remotetv.execclient", ["create_executor_client", "create_client", "make_client", "connect",
                                     "ExecutorClient", "UnixExecutorClient", "Client"]),
}


def _call_factory(fn: Any, cfg: dict[str, Any]) -> Any:
    try:
        sig = inspect.signature(fn)
        params = list(sig.parameters.values())
    except (TypeError, ValueError):
        params = []
    if params and all(p.kind == p.KEYWORD_ONLY or (p.default is not p.empty) for p in params) and not any(
            p.kind == p.VAR_POSITIONAL for p in params) and len(params) > 1:
        names = {p.name for p in params}
        return fn(**{k: v for k, v in cfg.items() if k in names})
    try:
        return fn(cfg)
    except TypeError:
        names = {p.name for p in params}
        return fn(**{k: v for k, v in cfg.items() if k in names})


def _resolve(spec: str, lane: str) -> Any | None:
    if ":" in spec:
        mod, attr = spec.split(":", 1)
        return getattr(importlib.import_module(mod), attr)
    pkg, names = _CANDIDATES[lane]
    try:
        m = importlib.import_module(pkg)
    except Exception as e:
        log.info("%s not importable: %s", pkg, e)
        return None
    for n in names:
        obj = getattr(m, n, None)
        if obj is not None and not (inspect.isclass(obj) and getattr(obj, "_is_protocol", False)):
            return obj
    return None


async def _maybe_await(x: Any) -> Any:
    if inspect.isawaitable(x):
        return await x
    return x


async def load_tv(cfg: dict[str, Any], fake: bool = False) -> tuple[Any, str]:
    spec = str(cfg.get("driver", "auto"))
    if fake or spec == "fake":
        from .fakes import FakeTV
        return FakeTV(), "fake"
    fn = _resolve(spec, "tv")
    if fn is None:
        log.warning("No TV driver found (remotetv.tv.create_driver); using the in-memory FakeTV")
        from .fakes import FakeTV
        return FakeTV(), "fake (driver missing)"
    return await _maybe_await(_call_factory(fn, cfg)), f"{getattr(fn, '__module__', '?')}.{getattr(fn, '__name__', '?')}"


async def load_planner(cfg: dict[str, Any]) -> tuple[Any, str]:
    spec = str(cfg.get("planner", "auto"))
    if spec in ("none", "off", ""):
        return None, "none"
    fn = _resolve(spec, "ai")
    if fn is None:
        return None, "none (remotetv.ai.create_planner missing)"
    try:
        return await _maybe_await(_call_factory(fn, cfg)), f"{fn.__module__}.{fn.__name__}"
    except Exception as e:
        log.warning("planner failed to start: %s", e)
        return None, f"none (planner error: {e})"


async def load_executor(cfg: dict[str, Any]) -> tuple[Any, dict[str, Any], str]:
    spec = str(cfg.get("client", "none"))
    if spec in ("none", "off", ""):
        return None, {}, "none"
    fn = _resolve(spec, "exec")
    if spec == "auto":
        try:
            mod = importlib.import_module("remotetv.execclient")
            if hasattr(mod, "make_executor_client"):
                fn = None
                client = mod.make_executor_client(cfg.get("socket"))
                caps_raw = await client.capabilities()
                caps = caps_raw.get("caps", caps_raw) if isinstance(caps_raw, dict) else {}
                # At boot systemd may start us before the executor has opened its socket: wait a bit.
                waited, wait_s = 0.0, float(cfg.get("connect_wait_s", 15.0)) if cfg.get("socket") else 0.0
                while not any(caps.values()) and waited < wait_s:
                    if waited == 0.0:
                        log.info("waiting up to %.0f s for the executor at %s", wait_s, cfg.get("socket"))
                    await asyncio.sleep(0.5)
                    waited += 0.5
                    caps_raw = await client.capabilities()
                    caps = caps_raw.get("caps", caps_raw) if isinstance(caps_raw, dict) else {}
                if not any(caps.values()):
                    log.warning("executor at %s not reachable or has no capabilities", cfg.get("socket"))
                return client, dict(caps), "remotetv.execclient.make_executor_client"
        except Exception as e:
            log.warning("executor unavailable: %s", e)
            return None, {}, f"none (executor error: {e})"
    if fn is None:
        return None, {}, "none (remotetv.execclient.create_executor_client missing)"
    try:
        client = await _maybe_await(_call_factory(fn, cfg))
        for m in ("connect", "start", "open"):
            if hasattr(client, m) and callable(getattr(client, m)) and m != "call":
                try:
                    await _maybe_await(getattr(client, m)())
                except TypeError:
                    pass
                break
        caps_raw = await client.capabilities()
        caps = caps_raw.get("caps", caps_raw) if isinstance(caps_raw, dict) else {}
        return client, dict(caps), f"{fn.__module__}.{fn.__name__}"
    except Exception as e:
        log.warning("executor unavailable: %s", e)
        return None, {}, f"none (executor error: {e})"
