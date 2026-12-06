"""SamsungTVDriver: implements interfaces.TVDriver over WSS :8002, REST :8001, UPnP, WoL.

Status rules (plan 4.6/4.7):
- Relative actions (keys, text, volume steps, toggles) are sent once. `failed` means the
  delivery provably did not happen (`data["delivered"] is False`), so the router may try
  another channel. A sent key is `sent_unverified` (the TV may ack a key it ignores).
- Absolute actions (launch, set volume, set mute) are verified by readback where possible.
"""
from __future__ import annotations

import asyncio
import base64
import logging
import time
from typing import Any

import aiohttp

from ..interfaces import AppInfo, Status, StepResult, ToolCall, TVState
from .catalog import CATALOG
from .config import SamsungConfig
from .http import RestClient, TVHttpError, TVUnreachable, UpnpClient
from .remote import ConnState, Listener, NotConnected, PairingError, RemoteChannel
from .tokens import TokenStore
from .wol import arp_mac, send_wol_to, wol_targets

log = logging.getLogger("remotetv.tv")

VALID_PRESS = ("Click", "Press", "Release")
WAKE_WINDOW_S = 120.0  # an unreachable->answering transition this soon after WoL is "strong"


# The TV announces its keyboard only when it opens (ms.remote.imeStart), not to a later connection:
# a box opened before the phone connected must be closed and opened again.
KEYBOARD_CLOSED = ("The TV keyboard isn't open. Open a search box on the TV first; if one is already open, "
                   "close it and open it again. Apps with their own keyboard, like YouTube and Netflix, "
                   "can't take phone typing.")


def _r(name: str, args: dict[str, Any], status: Status, channel: str | None, detail: str = "",
       **data: Any) -> StepResult:
    return StepResult(tool=ToolCall(name, args), status=status, channel=channel, detail=detail,
                      data=data)


class SamsungTVDriver:
    def __init__(self, cfg: SamsungConfig, tokens: TokenStore | None = None) -> None:
        self.cfg = cfg
        self.tokens = tokens or TokenStore(None)
        self._http: aiohttp.ClientSession | None = None
        self._listeners: list[Listener] = []
        self.rest = RestClient(cfg, self._session)
        self.upnp = UpnpClient(cfg, self._session)
        self.remote = RemoteChannel(cfg, self.tokens, self._session, self._emit, self._probe)
        self._key_lock = asyncio.Lock()
        self._last_key_at = 0.0
        self._text_session: int | None = None   # remote.ime_session the broadcast was sent for
        self._last_launched: str | None = None
        self._apps_cache: list[AppInfo] | None = None
        self._wake_sent_at: float | None = None
        self._rest_reachable: bool | None = None
        self.rest_power_state: str | None = None   # PowerState in the last REST answer; None = no answer
        self._strong_on = False
        self.device: dict[str, Any] = {}

    # ------------------------------------------------------------ plumbing
    def _session(self) -> aiohttp.ClientSession:
        if self._http is None or self._http.closed:
            self._http = aiohttp.ClientSession(
                connector=aiohttp.TCPConnector(limit=16, ssl=False))
        return self._http

    def add_listener(self, cb: Listener) -> None:
        """cb(event, data). Events: "conn_state" {"state","detail"}, "cert_changed",
        and every TV event (e.g. "ms.remote.imeStart", "ms.remote.imeEnd")."""
        self._listeners.append(cb)

    def _emit(self, event: str, data: dict[str, Any]) -> None:
        for cb in list(self._listeners):
            try:
                res = cb(event, data)
                if asyncio.iscoroutine(res):
                    asyncio.get_running_loop().create_task(res)
            except Exception:  # noqa: BLE001
                log.exception("tv listener failed")

    async def _probe(self) -> bool:
        try:
            await self.rest.device_info(timeout=1.5)
            return True
        except (TVUnreachable, TVHttpError):
            return False

    @property
    def conn_state(self) -> str:
        return self.remote.state.value

    @property
    def connection_state(self) -> str:
        """Alias read by core/state.py."""
        return self.remote.state.value

    @property
    def ime_open(self) -> bool:
        return self.remote.ime_open

    @property
    def paired(self) -> bool:
        return self.remote.has_credentials()

    # ------------------------------------------------------------ lifecycle
    async def connect(self) -> None:
        """Open the remote channel (pairs if needed: the TV shows Allow; listen for
        conn_state=awaiting_allow). Raises TVUnreachable / PairingError."""
        await self.remote.connect()
        asyncio.get_running_loop().create_task(self._refresh_device_info())

    async def pair(self) -> str:
        """Explicit pairing from the app. Returns the final connection state value."""
        try:
            await self.remote.connect()
        except (TVUnreachable, PairingError):
            pass
        return self.remote.state.value

    async def prewarm(self) -> str:
        """tv.prewarm (6.2): reopen the socket if it dropped, without prompting a new pairing."""
        await self._ensure_ws()
        return self.remote.state.value

    def forget_pairing(self) -> None:
        self.tokens.update(self.cfg.tv_id, token=None)

    async def close(self) -> None:
        await self.remote.close()
        if self._http is not None:
            await self._http.close()
            self._http = None

    async def _ensure_ws(self) -> bool:
        if self.remote.connected:
            return True
        if not self.remote.has_credentials():
            return False  # never raise a surprise Allow prompt from a command; use pair()
        try:
            await self.remote.connect()
            return True
        except (TVUnreachable, PairingError):
            return False

    async def _refresh_device_info(self) -> dict[str, Any]:
        try:
            info = await self.rest.device_info()
        except (TVUnreachable, TVHttpError):
            return self.device
        self.device = info
        dev = info.get("device") or {}
        mac = dev.get("wifiMac")
        if mac and not self.cfg.mac_wireless and self.tokens.get(self.cfg.tv_id).get(
                "mac_wireless") != mac:
            self.tokens.update(self.cfg.tv_id, mac_wireless=mac)
        # Fallback for sets whose wifiMac isn't the port in use: ARP, as the TV just answered.
        lan = await arp_mac(self.cfg.host)
        if lan and self.tokens.get(self.cfg.tv_id).get("mac_lan") != lan:
            self.tokens.update(self.cfg.tv_id, mac_lan=lan)
            log.info("TV network port MAC learned from ARP: %s", lan)
        return info

    async def device_info(self) -> dict[str, Any]:
        return await self._refresh_device_info()

    # ------------------------------------------------------------------ keys
    async def _send_paced(self, msg: dict[str, Any]) -> None:
        async with self._key_lock:
            gap = self.cfg.key_interval_ms / 1000 - (time.monotonic() - self._last_key_at)
            if gap > 0:
                await asyncio.sleep(gap)
            try:
                await self.remote.send(msg)
            finally:
                self._last_key_at = time.monotonic()

    async def send_key(self, key: str, *, press: str = "Click") -> StepResult:
        args = {"key": key, "press": press}
        if press not in VALID_PRESS or not key:
            return _r("send_key", args, Status.FAILED, "samsung_ws", "invalid key or press",
                      delivered=False)
        if not await self._ensure_ws():
            return _r("send_key", args, Status.FAILED, "samsung_ws",
                      f"not connected ({self.conn_state})", delivered=False,
                      conn_state=self.conn_state)
        msg = {"method": "ms.remote.control",
               "params": {"Cmd": press, "DataOfCmd": key, "Option": "false",
                          "TypeOfRemote": "SendRemoteKey"}}
        try:
            await self._send_paced(msg)
        except NotConnected as e:
            return _r("send_key", args, Status.FAILED, "samsung_ws", str(e), delivered=False,
                      conn_state=self.conn_state)
        if key in ("KEY_POWER", "KEY_POWEROFF"):
            self._strong_on = False
        return _r("send_key", args, Status.SENT_UNVERIFIED, "samsung_ws", "sent", delivered=True)

    async def send_keys(self, keys: list[str], *, repeat: int = 1) -> StepResult:
        """Send a sequence once, paced. Stops at the first delivery failure."""
        sent = 0
        total = len(keys) * max(1, repeat)
        for _ in range(max(1, repeat)):
            for k in keys:
                r = await self.send_key(k)
                if r.status == Status.FAILED:
                    return _r("press_keys", {"keys": keys, "repeat": repeat}, Status.FAILED if
                              sent == 0 else Status.SENT_UNVERIFIED, "samsung_ws",
                              f"sent {sent} of {total}: {r.detail}", delivered=sent > 0,
                              sent=sent, total=total)
                sent += 1
        return _r("press_keys", {"keys": keys, "repeat": repeat}, Status.SENT_UNVERIFIED,
                  "samsung_ws", "sent", delivered=True, sent=sent, total=total)

    async def move_pointer(self, dx: int, dy: int) -> StepResult:
        args = {"dx": dx, "dy": dy}
        if not await self._ensure_ws():
            return _r("pointer", args, Status.FAILED, "samsung_ws", "not connected",
                      delivered=False)
        msg = {"method": "ms.remote.control",
               "params": {"Cmd": "Move", "Position": {"x": int(dx), "y": int(dy), "Time": "0"},
                          "TypeOfRemote": "ProcessMouseDevice"}}
        try:
            await self.remote.send(msg)   # pointer moves are not paced like keys
        except NotConnected as e:
            return _r("pointer", args, Status.FAILED, "samsung_ws", str(e), delivered=False)
        return _r("pointer", args, Status.SENT_UNVERIFIED, "samsung_ws", "sent", delivered=True)

    # ------------------------------------------------------------------ apps
    async def launch_app(self, app_id: str, meta_tag: str | None = None) -> StepResult:
        """[meta_tag]: launch data for the app (a deep link). REST can't carry it, so it goes as a
        WebSocket DEEP_LINK launch. What each app accepts is undocumented (v4 5.10; tested per app)."""
        args: dict[str, Any] = {"app_id": app_id}
        channel: str | None = "samsung_rest"
        if meta_tag:
            args["deep_link"] = True                      # the payload itself may be a search: not logged
            channel = await self._ws_launch(app_id, meta_tag)
        else:
            try:
                await self.rest.launch(app_id)
            except TVHttpError as e:
                if e.status == 404:
                    return _r("launch_app", args, Status.FAILED, "samsung_rest", "app not installed",
                              delivered=True, not_installed=True)
                channel = await self._ws_launch(app_id)
            except TVUnreachable:
                channel = await self._ws_launch(app_id)
        if channel is None:
            return _r("launch_app", args, Status.FAILED, "samsung_rest",
                      "TV unreachable (REST and WebSocket)", delivered=False)
        self._last_launched = app_id
        # verify by REST app status (absolute action: safe to poll)
        loop = asyncio.get_running_loop()
        deadline = loop.time() + self.cfg.launch_verify_s
        last: dict[str, Any] | None = None
        while loop.time() < deadline:
            await asyncio.sleep(0.25)
            try:
                last = await self.rest.app_status(app_id)
            except (TVUnreachable, TVHttpError):
                break
            if last and (last.get("visible") is True or
                         ("visible" not in last and last.get("running") is True)):
                return _r("launch_app", args, Status.VERIFIED, channel, "app is in foreground",
                          delivered=True, app_status=last)
        return _r("launch_app", args, Status.SENT_UNVERIFIED, channel,
                  "launch sent; foreground not confirmed", delivered=True, app_status=last)

    async def _ws_launch(self, app_id: str, meta_tag: str = "") -> str | None:
        if not await self._ensure_ws():
            return None
        action = "DEEP_LINK" if meta_tag else self.cfg.launch_action_type
        msg = {"method": "ms.channel.emit",
               "params": {"event": "ed.apps.launch", "to": "host",
                          "data": {"action_type": action, "appId": app_id, "metaTag": meta_tag}}}
        try:
            await self.remote.send(msg)
        except NotConnected:
            return None
        return "samsung_ws"

    async def close_app(self, app_id: str) -> StepResult:
        try:
            await self.rest.close_app(app_id)
        except (TVUnreachable, TVHttpError) as e:
            return _r("close_app", {"app_id": app_id}, Status.FAILED, "samsung_rest", str(e))
        return _r("close_app", {"app_id": app_id}, Status.SENT_UNVERIFIED, "samsung_rest", "sent")

    async def app_status(self, app_id: str) -> dict[str, Any] | None:
        try:
            return await self.rest.app_status(app_id)
        except (TVUnreachable, TVHttpError):
            return None

    async def list_apps(self, *, refresh: bool = False) -> list[AppInfo]:
        if self._apps_cache is not None and not refresh:
            return list(self._apps_cache)
        apps: list[AppInfo] = []
        if await self._ensure_ws():
            waiter = asyncio.ensure_future(
                self.remote.wait_event("ed.installedApp.get", self.cfg.installed_apps_timeout_s))
            await asyncio.sleep(0)
            try:
                await self.remote.send({"method": "ms.channel.emit",
                                        "params": {"event": "ed.installedApp.get",
                                                   "to": "host"}})
                reply = await waiter
            except NotConnected:
                waiter.cancel()
                reply = None
            items = (((reply or {}).get("data") or {}).get("data")) or []
            for it in items:
                if isinstance(it, dict) and it.get("appId"):
                    apps.append(AppInfo(str(it["appId"]), str(it.get("name") or it["appId"])))
        complete = True
        if not apps:
            apps, complete = await self._probe_catalog()
        if apps and complete:
            self._apps_cache = apps
        return list(apps)

    STATE_APP_CHECK_S = 2.0      # get_state's app check; the state poll allows 4 s in all
    PROBE_ATTEMPTS = 2           # per candidate id, on a dropped or timed-out request
    PROBE_GIVE_UP_AFTER = 3      # consecutive unanswered ids: the TV went away, stop probing

    async def _probe_catalog(self) -> tuple[list[AppInfo], bool]:
        """Probe the known catalog by REST app status, one request at a time.

        Real sets answer GET applications/<id> slowly and serially (2020 TU7000: ~1.5 s each;
        three in parallel took 1.5 / 4.6 / 4.6 s), so parallel probing only adds timeouts.
        The first installed candidate id per app wins and its other ids are skipped.
        Returns (apps, complete); an incomplete list (the TV stopped answering) is not cached.
        """
        out: list[AppInfo] = []
        misses = 0
        for name, ids, _ in CATALOG:
            for app_id in ids:
                answered, st = False, None
                for attempt in range(self.PROBE_ATTEMPTS):
                    try:
                        st = await self.rest.app_status(app_id)
                        answered = True
                        break
                    except TVHttpError:
                        answered = True          # the TV answered (an error is not "installed")
                        break
                    except TVUnreachable:
                        if attempt + 1 < self.PROBE_ATTEMPTS:
                            await asyncio.sleep(0.5)
                if not answered:
                    misses += 1
                    if misses >= self.PROBE_GIVE_UP_AFTER:
                        log.info("app probe stopped: TV stopped answering (%d apps found)", len(out))
                        return out, False
                    continue
                misses = 0
                if st is not None:
                    # the catalog name, not the TV's ("Spotify - Music and Podcasts"): it is
                    # what people say, and the entity resolver matches it
                    out.append(AppInfo(app_id, name))
                    break                        # first installed candidate id per name wins
        return out, True

    # ------------------------------------------------------------------ text
    async def send_text(self, text: str, *, submit: bool = False) -> StepResult:
        """network_text (6.9): sends the whole string (replaces the TV keyboard field).

        It reaches only the TV's own keyboard, so nothing is sent unless the TV reported it open
        (ms.remote.imeStart). The textReceived broadcast goes once per TV keyboard: a 2020 TU7000
        ignored text without it and closed the field. That set also commits the text and closes the
        field by itself (imeDone); then submit sends nothing more."""
        args = {"text": "<redacted>" if text else "", "submit": submit}
        if not await self._ensure_ws():
            return _r("type_text", args, Status.FAILED, "samsung_ws", "not connected",
                      delivered=False, method="network_text")
        if not self.remote.ime_open:
            return _r("type_text", args, Status.FAILED, "samsung_ws", KEYBOARD_CLOSED,
                      delivered=False, method="network_text", ime_open=False, reason="keyboard_closed")
        try:
            if self.cfg.text_received_broadcast and self._text_session != self.remote.ime_session:
                await self.remote.send({"method": "ms.channel.emit",
                                        "params": {"event": "custom.remote.textReceived",
                                                   "to": "broadcast"}})
            self._text_session = self.remote.ime_session
            if text:
                await self.remote.send({
                    "method": "ms.remote.control",
                    "params": {"Cmd": base64.b64encode(text.encode("utf-8")).decode(),
                               "DataOfCmd": "base64", "TypeOfRemote": "SendInputString"}})
                self.remote.text_sent_at = asyncio.get_running_loop().time()
        except NotConnected as e:
            return _r("type_text", args, Status.FAILED, "samsung_ws", str(e), delivered=False,
                      method="network_text")
        committed = False
        if submit:
            committed = bool(text) and await self._field_closed(self.cfg.text_commit_wait_s)
            if committed:
                self._text_session = None
            else:
                r = await self.end_text()
                if r.status == Status.FAILED:
                    return _r("type_text", args, Status.SENT_UNVERIFIED, "samsung_ws",
                              "text sent; submit failed", delivered=True, method="network_text")
        return _r("type_text", args, Status.SENT_UNVERIFIED, "samsung_ws",
                  "typed; the TV closed its keyboard" if committed else "sent",
                  delivered=True, method="network_text", ime_open=self.remote.ime_open,
                  committed=committed)

    async def _field_closed(self, timeout: float) -> bool:
        """True once the TV closes its keyboard (it committed the text), within [timeout]."""
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout
        while self.remote.ime_open and loop.time() < deadline:
            await asyncio.sleep(0.05)
        return not self.remote.ime_open

    async def end_text(self) -> StepResult:
        """Submit / close the TV keyboard (SendInputEnd, or Enter per profile)."""
        self._text_session = None
        if self.cfg.text_submit == "enter":
            return await self.send_key("KEY_ENTER")
        if not await self._ensure_ws():
            return _r("end_text", {}, Status.FAILED, "samsung_ws", "not connected",
                      delivered=False)
        try:
            await self.remote.send({"method": "ms.remote.control",
                                    "params": {"TypeOfRemote": "SendInputEnd"}})
        except NotConnected as e:
            return _r("end_text", {}, Status.FAILED, "samsung_ws", str(e), delivered=False)
        return _r("end_text", {}, Status.SENT_UNVERIFIED, "samsung_ws", "sent", delivered=True)

    # ---------------------------------------------------------------- volume
    def _volume_readable(self) -> bool:
        return self.cfg.audio_output == "tv_speakers"

    async def get_volume(self) -> int | None:
        if not self._volume_readable():
            return None
        try:
            return await self.upnp.get_volume()
        except (TVUnreachable, TVHttpError, ValueError):
            return None

    async def get_mute(self) -> bool | None:
        if not self._volume_readable():
            return None
        try:
            return await self.upnp.get_mute()
        except (TVUnreachable, TVHttpError, ValueError):
            return None

    async def set_volume(self, level: int) -> StepResult:
        level = max(0, min(100, int(level)))
        args = {"level": level}
        if not self._volume_readable():
            return _r("set_volume", args, Status.UNSUPPORTED, "upnp",
                      f"absolute volume not available for audio output "
                      f"'{self.cfg.audio_output}'; offer up/down", delivered=False)
        try:
            await self.upnp.set_volume(level)
        except TVUnreachable as e:
            return _r("set_volume", args, Status.FAILED, "upnp", str(e), delivered=False)
        except TVHttpError as e:
            return _r("set_volume", args, Status.FAILED, "upnp", str(e), delivered=False)
        got = await self.get_volume()
        if got == level:
            return _r("set_volume", args, Status.VERIFIED, "upnp", f"volume {got}",
                      delivered=True, volume=got)
        return _r("set_volume", args, Status.SENT_UNVERIFIED, "upnp",
                  "readback mismatch" if got is not None else "no readback",
                  delivered=True, volume=got)

    async def adjust_volume(self, delta: int) -> StepResult:
        """Relative: steps sent once over the WS key channel; readback if any."""
        args = {"delta": delta}
        if delta == 0:
            return _r("adjust_volume", args, Status.VERIFIED, None, "no change")
        before = await self.get_volume()
        key = "KEY_VOLUP" if delta > 0 else "KEY_VOLDOWN"
        r = await self.send_keys([key], repeat=abs(int(delta)))
        if r.status == Status.FAILED:
            return _r("adjust_volume", args, Status.FAILED, "samsung_ws", r.detail,
                      delivered=False)
        await asyncio.sleep(0.05)
        after = await self.get_volume()
        sent = r.data.get("sent", 0)
        if before is not None and after is not None and \
                after == max(0, min(100, before + (sent if delta > 0 else -sent))) and \
                sent == abs(delta):
            return _r("adjust_volume", args, Status.VERIFIED, "samsung_ws", f"volume {after}",
                      delivered=True, volume=after, sent=sent)
        return _r("adjust_volume", args, Status.SENT_UNVERIFIED, "samsung_ws", r.detail,
                  delivered=True, volume=after, sent=sent)

    async def set_mute(self, on: bool | None) -> StepResult:
        """on=None toggles. With a UPnP setter the result is verified; otherwise the
        toggle key is sent and reported as "toggled"."""
        args = {"on": "toggle" if on is None else on}
        if on is not None and self._volume_readable():
            try:
                await self.upnp.set_mute(on)
                got = await self.get_mute()
                if got == on:
                    return _r("mute", args, Status.VERIFIED, "upnp", f"muted={got}",
                              delivered=True, muted=got)
                return _r("mute", args, Status.SENT_UNVERIFIED, "upnp", "readback mismatch",
                          delivered=True, muted=got)
            except (TVUnreachable, TVHttpError):
                pass  # setter delivery failed before the TV acted: fall back to the toggle key
        r = await self.send_key("KEY_MUTE")
        r.tool = ToolCall("mute", args)
        if r.status != Status.FAILED:
            r.detail = "toggled"
        return r

    # ----------------------------------------------------------------- power
    async def wake_on_lan(self) -> StepResult:
        macs = list(self.cfg.macs)
        known = self.tokens.get(self.cfg.tv_id)
        for learned in (known.get("mac_lan"), known.get("mac_wireless")):
            if learned and learned.lower().replace("-", ":") not in [m.lower().replace("-", ":") for m in macs]:
                macs.append(learned)
        if not macs:
            return _r("wake_on_lan", {}, Status.UNSUPPORTED, "wol",
                      "no TV MAC known (set mac_wired/mac_wireless)", delivered=False)
        targets = wol_targets(self.cfg.wol_host, self.cfg.wol_port, self.cfg.host)
        try:
            n = await send_wol_to(macs, targets, self.cfg.wol_packets, self.cfg.wol_interval_ms)
        except (OSError, ValueError) as e:
            return _r("wake_on_lan", {}, Status.FAILED, "wol", str(e), delivered=False)
        self._wake_sent_at = time.monotonic()
        return _r("wake_on_lan", {}, Status.SENT_UNVERIFIED, "wol", f"{n} packets",
                  delivered=True, macs=macs, packets=n, targets=[f"{h}:{p}" for h, p in targets])

    async def power_key_if_standby(self) -> StepResult:
        """Network standby (6.6): for a minute or two after it's turned off, a Samsung set's REST
        still answers with PowerState "standby" and its remote-control WebSocket still takes keys,
        so KEY_POWER turns it back on, with no WoL setting needed. KEY_POWER toggles, so it's sent
        only when the TV itself just said "standby" (REST answered; an unreachable REST also
        happens while a set that is on is busy). Never raises a pairing prompt."""
        args = {"key": "KEY_POWER"}
        if self.rest_power_state != "standby":
            return _r("send_key", args, Status.UNSUPPORTED, "samsung_ws",
                      "the TV didn't report standby", delivered=False)
        if not await self._ensure_ws():
            return _r("send_key", args, Status.FAILED, "samsung_ws",
                      f"remote-control session not available ({self.conn_state})", delivered=False)
        try:   # re-read: it may have turned on (or gone to deep standby) meanwhile
            info = await self.rest.device_info(timeout=min(1.5, self.cfg.rest_timeout_s))
        except (TVUnreachable, TVHttpError):
            info = {}
        pf = str(((info or {}).get("device") or {}).get("PowerState") or "").lower()
        if pf != "standby":
            return _r("send_key", args, Status.UNSUPPORTED, "samsung_ws",
                      f"the TV no longer reports standby ({pf or 'no answer'})", delivered=False)
        r = await self.send_key("KEY_POWER")
        if r.status != Status.FAILED:
            self._wake_sent_at = time.monotonic()
        return r

    async def wait_until_on(self, timeout_s: float, *, poll_s: float = 0.5) -> TVState:
        """Poll until REST answers (or timeout). Returns the last state (power evidence
        'strong' if it came from an unreachable->answering transition after WoL)."""
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout_s
        st = await self.get_state(read_volume=False)
        while not (st.power == "on") and loop.time() < deadline:
            await asyncio.sleep(poll_s)
            st = await self.get_state(read_volume=False)
        return st

    async def wait_ws(self, timeout_s: float) -> bool:
        """Readiness wait (6.6 step 8): wait for the remote channel to be connected."""
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout_s
        while loop.time() < deadline:
            if await self._ensure_ws():
                return True
            await asyncio.sleep(0.5)
        return self.remote.connected

    # ----------------------------------------------------------------- state
    async def get_state(self, *, read_volume: bool = True) -> TVState:
        st = TVState()
        now = time.monotonic()
        try:
            info = await self.rest.device_info(timeout=min(1.5, self.cfg.rest_timeout_s))
            reachable = True
        except (TVUnreachable, TVHttpError):
            info, reachable = {}, False
        prev = self._rest_reachable
        self._rest_reachable = reachable
        self.rest_power_state = str(((info or {}).get("device") or {}).get("PowerState") or "").lower() \
            if reachable else None
        if not reachable:
            self._strong_on = False
            st.power = "standby"
            st.evidence["power"] = "weak"   # could be the network (4.4)
            if self.remote.connected and "ws_session" in self.cfg.evidence_strong:
                st.power, st.evidence["power"] = "on", "strong"
            return st
        self.device = info or self.device
        if prev is False and self._wake_sent_at is not None and \
                now - self._wake_sent_at < WAKE_WINDOW_S:
            self._strong_on = True   # unreachable -> answering after a wake signal
        dev = (info or {}).get("device") or {}
        pf = str(dev.get("PowerState") or "").lower()
        strong_field = "rest_power_field" in self.cfg.evidence_strong
        if pf in ("standby", "off"):
            st.power = "standby"
            st.evidence["power"] = "strong" if strong_field else "weak"
            self._strong_on = False
        else:
            st.power = "on"
            strong = self._strong_on or (pf == "on" and strong_field) or \
                (self.remote.connected and "ws_session" in self.cfg.evidence_strong)
            st.evidence["power"] = "strong" if strong else "weak"
        if st.power == "on" and read_volume and self._volume_readable():
            vol, muted = await asyncio.gather(self.get_volume(), self.get_mute())
            if vol is not None:
                st.volume, st.evidence["volume"] = vol, "strong"
            if muted is not None:
                st.muted, st.evidence["muted"] = muted, "strong"
        if st.power == "on" and self._last_launched:
            # App status is slow on some sets (~1.5 s, longer when queued behind a catalog probe):
            # bound it so a slow answer leaves only the app unknown, not the whole state poll.
            try:
                s = await asyncio.wait_for(self.app_status(self._last_launched),
                                           timeout=self.STATE_APP_CHECK_S)
            except asyncio.TimeoutError:
                s = None
            if s and s.get("visible") is True:
                st.app, st.evidence["app"] = self._last_launched, "strong"
        return st
