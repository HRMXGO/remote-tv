"""Pairing and per-device credentials (plan 9.1, simplified: every phone is an owner tonight).

Credentials are 256 random bits; only SHA-256 hashes are stored. A pairing window lasts
5 minutes and accepts ONE use of either the 128-bit secret or the 8-char human code.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import secrets
import time
from collections import deque
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

PAIR_WINDOW_S = 300
CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTVWXYZ"   # no 0/O/1/I/L/U


def _b64(n: int) -> str:
    return base64.urlsafe_b64encode(secrets.token_bytes(n)).rstrip(b"=").decode()


def _h(s: str) -> str:
    return hashlib.sha256(s.encode()).hexdigest()


def normalize_code(code: str) -> str:
    return "".join(ch for ch in code.upper() if ch.isalnum())


@dataclass
class Device:
    device_id: str
    name: str
    role: str
    full_sha256: str
    quick_sha256: str
    created: float


class DeviceStore:
    def __init__(self, data_dir: Path) -> None:
        self.dir = data_dir / "secrets"
        self.dir.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(self.dir, 0o700)
        except OSError:
            pass
        self.path = self.dir / "devices.json"
        self.devices: dict[str, Device] = {}
        if self.path.exists():
            for d in json.loads(self.path.read_text()):
                self.devices[d["device_id"]] = Device(**d)

    def _save(self) -> None:
        tmp = self.path.with_suffix(".tmp")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump([asdict(d) for d in self.devices.values()], f)
            f.flush()
            os.fsync(f.fileno())
        tmp.replace(self.path)

    def add(self, name: str, role: str = "owner") -> tuple[Device, str, str]:
        full, quick = _b64(32), _b64(32)
        d = Device(f"dev_{secrets.token_hex(3)}", name[:64] or "phone", role, _h(full), _h(quick), time.time())
        self.devices[d.device_id] = d
        self._save()
        return d, full, quick

    def revoke(self, device_id: str) -> bool:
        if self.devices.pop(device_id, None):
            self._save()
            return True
        return False

    def authenticate(self, credential: str | None) -> tuple[Device, str] | None:
        """Returns (device, "full"|"quick")."""
        if not credential:
            return None
        h = _h(credential)
        for d in self.devices.values():
            if hmac.compare_digest(d.full_sha256, h):
                return d, "full"
            if hmac.compare_digest(d.quick_sha256, h):
                return d, "quick"
        return None

    def has_owner(self) -> bool:
        return any(d.role == "owner" for d in self.devices.values())


class RateLimiter:
    def __init__(self, limit: int, per_s: float, lockout_s: float = 0.0) -> None:
        self.limit, self.per_s, self.lockout_s = limit, per_s, lockout_s
        self.hits: dict[str, deque[float]] = {}
        self.locked: dict[str, float] = {}

    def allow(self, key: str) -> bool:
        now = time.monotonic()
        if self.locked.get(key, 0) > now:
            return False
        q = self.hits.setdefault(key, deque())
        while q and now - q[0] > self.per_s:
            q.popleft()
        if len(q) >= self.limit:
            if self.lockout_s:
                self.locked[key] = now + self.lockout_s
            return False
        q.append(now)
        return True


class PairingWindow:
    def __init__(self) -> None:
        self.secret: str | None = None
        self.code: str | None = None
        self.expires = 0.0

    def open(self, seconds: int = PAIR_WINDOW_S) -> tuple[str, str]:
        self.secret = _b64(16)
        raw = "".join(secrets.choice(CODE_ALPHABET) for _ in range(8))
        self.code = raw
        self.expires = time.monotonic() + seconds
        return self.secret, f"{raw[:4]}-{raw[4:]}"

    @property
    def is_open(self) -> bool:
        return self.secret is not None and time.monotonic() < self.expires

    def remaining_s(self) -> int:
        return max(0, int(self.expires - time.monotonic())) if self.is_open else 0

    def consume(self, secret: Any = None, code: Any = None) -> bool:
        if not self.is_open:
            return False
        ok = False
        if isinstance(secret, str) and secret and self.secret:
            ok = hmac.compare_digest(secret.encode(), self.secret.encode())
        if not ok and isinstance(code, str) and code and self.code:
            ok = hmac.compare_digest(normalize_code(code).encode(), self.code.encode())
        if ok:
            self.close()
        return ok

    def close(self) -> None:
        self.secret = self.code = None
        self.expires = 0.0
