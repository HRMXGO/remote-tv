"""Hub configuration (plan 10.2). One TOML file; secrets live in data_dir/secrets."""
from __future__ import annotations

import tomllib
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any


@dataclass
class InputCfg:
    port: str                       # "HDMI1"
    label: str = ""                 # "PlayStation"
    aliases: list[str] = field(default_factory=list)
    mechanism: str = "untested"     # "key" | "source_list" | "untested" (treated as "key", 6.8 candidate 1)


@dataclass
class AppCfg:
    name: str
    id: str
    aliases: list[str] = field(default_factory=list)


@dataclass
class WakeCfg:
    evidence_timeout_ms: int = 10_000
    ws_wait_ms: int = 10_000
    ui_ready_ms: int = 5_000
    poll_ms: int = 500


@dataclass
class ProfileCfg:
    audio_output: str = "tv_speakers"     # tv_speakers | cec_audio | other | unknown
    landing: str = "leave"                # leave | home | app:<id>
    key_interval_ms: int = 150
    hold_repeat_ms: int = 200
    cec_ivo_input_effect: str = "unknown" # none | switches_to_hub | unknown
    ir_discrete_on: str = "untested"      # proven | untested | broken
    ir_enabled: bool = False
    play_pause_mode: str = "alternate"    # alternate | play_key
    wake: WakeCfg = field(default_factory=WakeCfg)


@dataclass
class Config:
    hub_name: str = "Remote TV hub"
    data_dir: Path = Path("./data")
    hub_id: str | None = None
    # server
    bind: str = "0.0.0.0"
    port: int = 8443
    tls: bool = True
    web_root: Path | None = None
    allowed_hosts: list[str] = field(default_factory=list)
    host_check: bool = True
    # components
    tv: dict[str, Any] = field(default_factory=lambda: {"driver": "auto"})
    executor: dict[str, Any] = field(default_factory=lambda: {"client": "none"})
    ai: dict[str, Any] = field(default_factory=lambda: {"planner": "auto"})
    profile: ProfileCfg = field(default_factory=ProfileCfg)
    inputs: list[InputCfg] = field(default_factory=list)
    apps: list[AppCfg] = field(default_factory=list)
    state_poll_s: float = 5.0
    source_path: Path | None = None


def _resolve(base: Path, p: str | None) -> Path | None:
    if not p:
        return None
    path = Path(p).expanduser()
    return path if path.is_absolute() else (base / path).resolve()


def load_config(path: str | Path | None) -> Config:
    if path is None:
        return Config()
    p = Path(path).expanduser().resolve()
    with open(p, "rb") as f:
        raw = tomllib.load(f)
    return config_from_dict(raw, base=p.parent, source=p)


def config_from_dict(raw: dict[str, Any], base: Path | None = None, source: Path | None = None) -> Config:
    base = base or Path.cwd()
    hub = raw.get("hub", {})
    srv = raw.get("server", {})
    prof = raw.get("profile", {})
    wake = prof.get("wake", {})
    cfg = Config()
    cfg.source_path = source
    cfg.hub_name = hub.get("name", cfg.hub_name)
    cfg.data_dir = _resolve(base, hub.get("data_dir", "./data")) or cfg.data_dir
    cfg.hub_id = hub.get("hub_id")
    cfg.state_poll_s = float(hub.get("state_poll_s", cfg.state_poll_s))
    cfg.bind = srv.get("bind", cfg.bind)
    cfg.port = int(srv.get("port", cfg.port))
    cfg.tls = bool(srv.get("tls", cfg.tls))
    cfg.web_root = _resolve(base, srv.get("web_root"))
    cfg.allowed_hosts = list(srv.get("allowed_hosts", []))
    cfg.host_check = bool(srv.get("host_check", True))
    cfg.tv = {"driver": "auto", **raw.get("tv", {})}
    cfg.executor = {"client": "none", **raw.get("executor", {})}
    cfg.ai = {"planner": "auto", **raw.get("ai", {})}
    w = WakeCfg(**{k: int(v) for k, v in wake.items() if k in WakeCfg.__dataclass_fields__})
    pkw = {k: v for k, v in prof.items() if k in ProfileCfg.__dataclass_fields__ and k != "wake"}
    cfg.profile = ProfileCfg(**pkw, wake=w)
    cfg.inputs = [InputCfg(**i) for i in raw.get("inputs", [])]
    cfg.apps = [AppCfg(**a) for a in raw.get("apps", [])]
    return cfg
