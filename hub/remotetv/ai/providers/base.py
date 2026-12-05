"""Provider-neutral types for LLM adapters (plan 6.10)."""
from __future__ import annotations

import ipaddress
import os
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import urlparse


class ProviderError(RuntimeError):
    """Timeout, transport/HTTP error, refusal or misconfiguration: try the next provider."""

    def __init__(self, message: str, *, kind: str = "error") -> None:
        super().__init__(message)
        self.kind = kind            # error | timeout | refusal | config | http


@dataclass
class RawCall:
    id: str
    name: str
    args: dict[str, Any] | None          # None when the JSON could not be parsed
    parse_error: str | None = None


@dataclass
class ProviderReply:
    calls: list[RawCall] = field(default_factory=list)
    text: str = ""
    stop_reason: str | None = None
    ttft_ms: float | None = None
    total_ms: float = 0.0
    usage: dict[str, Any] = field(default_factory=dict)
    raw_assistant: Any = None             # provider-specific assistant content for replay


# Neutral transcript turns:
#   {"role": "user", "text": str}
#   {"role": "assistant", "reply": ProviderReply}
#   {"role": "tool_results", "results": [(call_id, content, is_error)], "text": str}
Turn = dict[str, Any]


class Provider:
    name: str = "provider"
    local: bool = False
    timeout_s: float | None = None        # per-provider cap inside the planner deadline

    async def complete(self, system: str, transcript: list[Turn], *, timeout: float) -> ProviderReply:
        raise NotImplementedError

    async def close(self) -> None:  # pragma: no cover - default no-op
        return None


def is_loopback(url: str) -> bool:
    host = urlparse(url).hostname or ""
    if host in ("localhost",):
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def plaintext_guard(base_url: str, has_key: bool, allow_plaintext_key: bool) -> None:
    """Plan 6.10: never send an API key over http:// to a non-loopback host unless allowed."""
    if has_key and urlparse(base_url).scheme == "http" and not is_loopback(base_url) \
            and not allow_plaintext_key:
        raise ProviderError(
            f"refusing to send an API key over plain HTTP to {urlparse(base_url).hostname}; "
            "use TLS, a keyless server, or set allow_plaintext_key", kind="config")


def env_secret(name: str | None) -> str | None:
    if not name:
        return None
    v = os.environ.get(name)
    return v or None
