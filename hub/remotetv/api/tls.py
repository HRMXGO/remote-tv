"""Per-hub self-signed TLS (9.1): generated on first boot with the openssl CLI, never baked in."""
from __future__ import annotations

import hashlib
import ipaddress
import os
import shutil
import socket
import ssl
import subprocess
from pathlib import Path


def local_ips() -> set[str]:
    ips: set[str] = {"127.0.0.1", "::1"}
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None):
            ips.add(str(info[4][0]).split("%")[0])
    except OSError:
        pass
    for target, fam in (("192.0.2.1", socket.AF_INET), ("2001:db8::1", socket.AF_INET6)):
        try:
            with socket.socket(fam, socket.SOCK_DGRAM) as s:
                s.connect((target, 9))      # no packet is sent for UDP connect
                ips.add(s.getsockname()[0].split("%")[0])
        except OSError:
            pass
    out = set()
    for ip in ips:
        try:
            out.add(str(ipaddress.ip_address(ip)))
        except ValueError:
            pass
    return out


def primary_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))
            return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"


def ensure_cert(data_dir: Path, hub_id: str) -> tuple[Path, Path]:
    d = data_dir / "tls"
    d.mkdir(parents=True, exist_ok=True)
    cert, key = d / "hub.crt", d / "hub.key"
    if cert.exists() and key.exists():
        return cert, key
    openssl = shutil.which("openssl")
    if not openssl:
        raise RuntimeError("openssl not found: install it, or set [server] tls = false for development")
    sans = [f"DNS:{hub_id}.local", "DNS:localhost"] + [f"IP:{ip}" for ip in sorted(local_ips())]
    subprocess.run([openssl, "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                    "-nodes", "-days", "825", "-subj", f"/CN={hub_id}.local", "-keyout", str(key), "-out", str(cert),
                    "-addext", "subjectAltName=" + ",".join(sans),
                    "-addext", "extendedKeyUsage=serverAuth"],
                   check=True, capture_output=True)
    os.chmod(key, 0o600)
    return cert, key


def cert_sha256(cert: Path) -> str:
    der = ssl.PEM_cert_to_DER_cert(cert.read_text())
    return hashlib.sha256(der).hexdigest()


def ssl_context(cert: Path, key: Path) -> ssl.SSLContext:
    ctx = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2   # 1.3 preferred; 1.2 floor for older Safari
    ctx.load_cert_chain(str(cert), str(key))
    return ctx
