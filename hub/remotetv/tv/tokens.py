"""Token + certificate-pin store (one JSON file, mode 0600, atomic writes)."""
from __future__ import annotations

import json
import os
import tempfile
import threading
import time
from typing import Any


class TokenStore:
    """Per-TV record: {"token", "cert_sha256", "client_name", "mac_wireless", "updated"}.

    `path=None` keeps everything in memory (tests)."""

    def __init__(self, path: str | None = None) -> None:
        self.path = os.path.expanduser(path) if path else None
        self._lock = threading.Lock()
        self._data: dict[str, dict[str, Any]] = {}
        if self.path and os.path.exists(self.path):
            try:
                with open(self.path) as f:
                    self._data = json.load(f).get("tvs", {})
            except (OSError, ValueError):
                self._data = {}

    def get(self, tv_id: str) -> dict[str, Any]:
        return dict(self._data.get(tv_id, {}))

    def token(self, tv_id: str) -> str | None:
        return self._data.get(tv_id, {}).get("token")

    def update(self, tv_id: str, **fields: Any) -> None:
        with self._lock:
            rec = self._data.setdefault(tv_id, {})
            for k, v in fields.items():
                if v is None:
                    rec.pop(k, None)
                else:
                    rec[k] = v
            rec["updated"] = int(time.time())
            self._save()

    def forget(self, tv_id: str) -> None:
        with self._lock:
            self._data.pop(tv_id, None)
            self._save()

    def _save(self) -> None:
        if not self.path:
            return
        d = os.path.dirname(self.path) or "."
        os.makedirs(d, mode=0o700, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=d, prefix=".tvtok-")
        try:
            with os.fdopen(fd, "w") as f:
                json.dump({"schema": 1, "tvs": self._data}, f, indent=1)
            os.chmod(tmp, 0o600)
            os.replace(tmp, self.path)
        except BaseException:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise
