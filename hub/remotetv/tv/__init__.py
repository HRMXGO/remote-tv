"""Samsung TV network drivers (lane: tv). See docs/impl/REPORT_tv.md."""
import dataclasses
import logging

from .catalog import CATALOG
from .config import SamsungConfig
from .driver import SamsungTVDriver
from .http import TVHttpError, TVUnreachable
from .remote import ConnState, PairingError
from .tokens import TokenStore

__all__ = ["SamsungTVDriver", "SamsungConfig", "TokenStore", "ConnState", "PairingError",
           "TVUnreachable", "TVHttpError", "CATALOG", "make_driver"]


DEFAULT_TOKEN_FILE = "~/.remotetv/tv_tokens.json"


def make_driver(tv_config: dict | None, token_file: str | None = None) -> SamsungTVDriver:
    """Build a driver from the `[tv]` table of config.toml (token_file may live there too).
    Tokens persist to DEFAULT_TOKEN_FILE unless told otherwise, so a hub restart does not
    raise a new Allow prompt on the TV."""
    d = dict(tv_config or {})
    token_file = d.pop("token_file", None) or token_file or DEFAULT_TOKEN_FILE
    # Simulator shorthand: port_base = 18000 -> REST B+1, WSS B+2, UPnP B+197, WoL B+9 on the sim
    # host, with the sim's MACs (explicit keys still win).
    port_base = d.pop("port_base", None)
    if port_base:
        sim = SamsungConfig.for_sim(int(port_base), host=d.get("host") or "127.0.0.1")
        for k in ("rest_port", "ws_port", "upnp_port", "wol_host", "wol_port", "mac_wireless", "mac_wired"):
            if not d.get(k):
                d[k] = getattr(sim, k)
    # `client_name` (config.example.toml) is SamsungConfig.name: the token-bound client name.
    if d.get("client_name"):
        d["name"] = d.pop("client_name")
    known = {f.name for f in dataclasses.fields(SamsungConfig)}
    other = sorted(set(d) - known)   # brain-level keys share [tv] (driver, text_method, ...)
    if other:
        logging.getLogger("remotetv.tv").debug("make_driver ignoring [tv] keys %s", other)
    return SamsungTVDriver(SamsungConfig.from_dict({k: v for k, v in d.items() if k in known}),
                           TokenStore(token_file))
