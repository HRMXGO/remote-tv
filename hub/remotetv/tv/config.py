"""Configuration for the Samsung drivers. `[tv]` in config.toml maps 1:1 onto SamsungConfig."""
from __future__ import annotations

import dataclasses
from dataclasses import dataclass, field
from typing import Any


@dataclass
class SamsungConfig:
    host: str = ""
    name: str = "RemoteTV Hub"         # client name shown on the TV; the token is bound to it
    tv_id: str = "tv_01"               # key in the token store
    # ports (real set: 8001 REST, 8002 WSS, 9197 UPnP, WoL UDP 9)
    rest_port: int = 8001
    ws_port: int = 8002
    use_tls: bool = True               # False: ws:// on ws_port with no token (pre-2016 sets)
    upnp_port: int = 9197
    upnp_desc_path: str = "/dmr"
    # Wake-on-LAN
    mac_wired: str = ""
    mac_wireless: str = ""
    wol_host: str = "255.255.255.255"  # broadcast address (use the subnet broadcast if needed)
    wol_port: int = 9
    wol_packets: int = 3
    wol_interval_ms: int = 100
    # certificate pinning: "warn" logs + flags a changed cert and still connects; "enforce" refuses
    pin_policy: str = "warn"
    # timing (profile values; conservative until S1/S8 measure them)
    key_interval_ms: int = 150
    connect_timeout_s: float = 4.0
    prompt_detect_s: float = 1.5       # no connect event by then => TV is showing Allow
    allow_timeout_s: float = 30.0
    rest_timeout_s: float = 2.0
    keepalive_s: float = 30.0          # 0 disables WS ping
    reconnect_backoff_s: tuple[float, ...] = (0.5, 1.0, 2.0, 5.0)
    sleep_poll_s: float = 10.0         # REST poll while the TV seems asleep
    auto_reconnect: bool = True
    launch_verify_s: float = 3.0
    # POST applications/<id> answers only once the app has started (2020 TU7000: ~4.3 s). With
    # rest_timeout_s it timed out and the app was launched again over the WebSocket.
    launch_timeout_s: float = 6.0
    launch_action_type: str = "DEEP_LINK"   # WS fallback launch: DEEP_LINK | NATIVE_LAUNCH
    installed_apps_timeout_s: float = 2.0
    # GET applications/<id> is slow and serialized on some sets (2020 TU7000: ~1.5 s each,
    # queued requests wait for each other), so it gets its own, longer timeout.
    app_status_timeout_s: float = 5.0
    # text entry (6.9)
    text_received_broadcast: bool = True    # send custom.remote.textReceived once per TV keyboard
    # On submit, wait this long for the TV to commit the text and close its field by itself
    # (2020 TU7000: ~0.5 s); only if it doesn't, send SendInputEnd / Enter.
    text_commit_wait_s: float = 1.5
    text_submit: str = "input_end"          # input_end | enter
    # audio output decides what "volume" means (6.7): tv_speakers | audio_system | other | unknown
    audio_output: str = "tv_speakers"
    # signals proven strong for this TV by S8 (4.4), e.g. ["rest_power_field", "ws_session"]
    evidence_strong: list[str] = field(default_factory=list)

    @classmethod
    def from_dict(cls, d: dict[str, Any] | None) -> "SamsungConfig":
        d = dict(d or {})
        names = {f.name for f in dataclasses.fields(cls)}
        unknown = set(d) - names
        if unknown:
            raise ValueError(f"unknown [tv] config keys: {sorted(unknown)}")
        if "reconnect_backoff_s" in d:
            d["reconnect_backoff_s"] = tuple(float(x) for x in d["reconnect_backoff_s"])
        return cls(**d)

    @classmethod
    def for_sim(cls, port_base: int = 18000, host: str = "127.0.0.1", **kw: Any) -> "SamsungConfig":
        base = dict(host=host, rest_port=port_base + 1, ws_port=port_base + 2,
                    upnp_port=port_base + 197, wol_host=host, wol_port=port_base + 9,
                    mac_wireless="02:00:5E:10:00:01", mac_wired="02:00:5E:10:00:02")
        base.update(kw)
        return cls(**base)

    @property
    def macs(self) -> list[str]:
        return [m for m in (self.mac_wired, self.mac_wireless) if m]
