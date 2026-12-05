"""REST (:8001) and UPnP RenderingControl (:9197) clients."""
from __future__ import annotations

import asyncio
import xml.etree.ElementTree as ET
from typing import Any, Callable
from xml.sax.saxutils import escape

import aiohttp

from .config import SamsungConfig

NET_ERRORS = (aiohttp.ClientError, asyncio.TimeoutError, OSError)


class TVUnreachable(Exception):
    """Connection refused / timed out / dropped: delivery provably did not happen."""


class TVHttpError(Exception):
    def __init__(self, status: int, body: str = "") -> None:
        super().__init__(f"HTTP {status}: {body[:200]}")
        self.status = status
        self.body = body


SessionGetter = Callable[[], aiohttp.ClientSession]


class RestClient:
    def __init__(self, cfg: SamsungConfig, session: SessionGetter) -> None:
        self.cfg = cfg
        self._session = session

    @property
    def base(self) -> str:
        return f"http://{self.cfg.host}:{self.cfg.rest_port}/api/v2/"

    async def _req(self, method: str, path: str, timeout: float | None = None) -> Any:
        t = aiohttp.ClientTimeout(total=timeout or self.cfg.rest_timeout_s)
        try:
            async with self._session().request(method, self.base + path, timeout=t) as r:
                text = await r.text()
                if r.status >= 400:
                    raise TVHttpError(r.status, text)
                try:
                    return await r.json(content_type=None)
                except ValueError:
                    return text
        except TVHttpError:
            raise
        except NET_ERRORS as e:
            raise TVUnreachable(f"{type(e).__name__}: {e}") from e

    async def device_info(self, timeout: float | None = None) -> dict[str, Any]:
        data = await self._req("GET", "", timeout)
        return data if isinstance(data, dict) else {}

    async def app_status(self, app_id: str) -> dict[str, Any] | None:
        """None if the TV says the app is not installed (404)."""
        try:
            data = await self._req("GET", f"applications/{app_id}", self.cfg.app_status_timeout_s)
        except TVHttpError as e:
            if e.status == 404:
                return None
            raise
        return data if isinstance(data, dict) else {}

    async def launch(self, app_id: str) -> None:
        await self._req("POST", f"applications/{app_id}", self.cfg.launch_timeout_s)

    async def close_app(self, app_id: str) -> None:
        await self._req("DELETE", f"applications/{app_id}")


RC_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"


class UpnpClient:
    """RenderingControl over SOAP. No event subscription (no inbound port, plan 9.3)."""

    def __init__(self, cfg: SamsungConfig, session: SessionGetter) -> None:
        self.cfg = cfg
        self._session = session
        self._control_url: str | None = None

    @property
    def origin(self) -> str:
        return f"http://{self.cfg.host}:{self.cfg.upnp_port}"

    async def _discover(self) -> str:
        if self._control_url:
            return self._control_url
        t = aiohttp.ClientTimeout(total=self.cfg.rest_timeout_s)
        try:
            async with self._session().get(self.origin + self.cfg.upnp_desc_path, timeout=t) as r:
                if r.status >= 400:
                    raise TVHttpError(r.status)
                xml = await r.text()
        except NET_ERRORS as e:
            raise TVUnreachable(f"upnp description: {e}") from e
        url = None
        try:
            root = ET.fromstring(xml)
            for svc in root.iter():
                if svc.tag.endswith("service"):
                    stype = next((c.text for c in svc if c.tag.endswith("serviceType")), "")
                    if stype and "RenderingControl" in stype:
                        url = next((c.text for c in svc if c.tag.endswith("controlURL")), None)
                        break
        except ET.ParseError:
            url = None
        url = (url or "/upnp/control/RenderingControl1").strip()
        if not url.startswith("http"):
            url = self.origin + ("" if url.startswith("/") else "/") + url
        self._control_url = url
        return url

    async def _soap(self, action: str, args: dict[str, Any]) -> str:
        url = await self._discover()
        body_args = "".join(f"<{k}>{escape(str(v))}</{k}>" for k, v in args.items())
        envelope = ('<?xml version="1.0" encoding="utf-8"?>'
                    '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
                    's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>'
                    f'<u:{action} xmlns:u="{RC_SERVICE}">{body_args}</u:{action}>'
                    '</s:Body></s:Envelope>')
        headers = {"Content-Type": 'text/xml; charset="utf-8"',
                   "SOAPACTION": f'"{RC_SERVICE}#{action}"'}
        t = aiohttp.ClientTimeout(total=self.cfg.rest_timeout_s)
        try:
            async with self._session().post(url, data=envelope.encode(), headers=headers,
                                            timeout=t) as r:
                text = await r.text()
                if r.status >= 400:
                    raise TVHttpError(r.status, text)
                return text
        except NET_ERRORS as e:
            self._control_url = None  # rediscover next time (address/port may have changed)
            raise TVUnreachable(f"upnp {action}: {e}") from e

    @staticmethod
    def _field(xml: str, name: str) -> str:
        root = ET.fromstring(xml)
        for el in root.iter():
            if el.tag.split("}")[-1] == name:
                return (el.text or "").strip()
        raise ValueError(f"{name} missing in SOAP response")

    async def get_volume(self) -> int:
        xml = await self._soap("GetVolume", {"InstanceID": 0, "Channel": "Master"})
        return int(self._field(xml, "CurrentVolume"))

    async def set_volume(self, level: int) -> None:
        await self._soap("SetVolume", {"InstanceID": 0, "Channel": "Master",
                                       "DesiredVolume": int(level)})

    async def get_mute(self) -> bool:
        xml = await self._soap("GetMute", {"InstanceID": 0, "Channel": "Master"})
        return self._field(xml, "CurrentMute") in ("1", "true", "True")

    async def set_mute(self, on: bool) -> None:
        await self._soap("SetMute", {"InstanceID": 0, "Channel": "Master",
                                     "DesiredMute": 1 if on else 0})
