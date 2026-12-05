#!/usr/bin/env python3
"""Run the executor contract suite against an executor.

  # the gadget on Wi-Fi (pin and key from BLE provisioning / the serial log)
  hub/.venv/bin/python firmware/esp32s3/conformance/run_conformance.py \
      --target tls://192.168.1.40:7878 --pin <spki sha256 hex> --kid bench --key <64 hex>

  # the host build of the firmware (spawned here, TLS + auth, random port)
  hub/.venv/bin/python firmware/esp32s3/conformance/run_conformance.py --hostsim

  # the Python executor, the oracle (spawned here, mock backend)
  hub/.venv/bin/python firmware/esp32s3/conformance/run_conformance.py --python-mock

Extra arguments after `--` go to pytest (e.g. `-- -k ir -x`).
Needs pytest and pytest-asyncio (both in hub/.venv).
"""
from __future__ import annotations

import argparse
import json
import os
import secrets
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
FW = HERE.parent
REPO = FW.parents[1]
HOSTSIM = FW / ".pio" / "build" / "hostsim" / "program"


def spawn_hostsim(extra: list[str]) -> tuple[subprocess.Popen, dict]:
    if not HOSTSIM.exists():
        subprocess.run(["pio", "run", "-e", "hostsim"], cwd=FW, check=True)
    kid, key = "conformance", secrets.token_hex(32)
    proc = subprocess.Popen([str(HOSTSIM), "--port", "0", "--key", f"{kid}:{key}", "--cec", *extra],
                            stdout=subprocess.PIPE, text=True)
    ready = json.loads(proc.stdout.readline())
    env = {"RTV_TARGET": f"tls://127.0.0.1:{ready['port']}", "RTV_PIN": ready["pin_sha256"],
           "RTV_KID": kid, "RTV_KEY": key}
    return proc, env


def spawn_python_mock() -> tuple[subprocess.Popen, dict]:
    sock = os.path.join(tempfile.mkdtemp(prefix="rtvc"), "exec.sock")
    py = REPO / "hub" / ".venv" / "bin" / "python"
    proc = subprocess.Popen([str(py if py.exists() else sys.executable), "-m", "remotetv_exec", "--mock",
                             "--socket", sock, "--mock-tv-power", "on"], cwd=REPO / "hub",
                            stdout=subprocess.PIPE, text=True)
    proc.stdout.readline()
    for _ in range(50):
        if os.path.exists(sock):
            break
        time.sleep(0.05)
    return proc, {"RTV_TARGET": f"unix:{sock}"}


def main() -> int:
    argv = sys.argv[1:]
    pytest_args: list[str] = []
    if "--" in argv:
        i = argv.index("--")
        argv, pytest_args = argv[:i], argv[i + 1:]
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument("--target", help="tls://host:7878, tcp://host:port or unix:/path")
    g.add_argument("--hostsim", action="store_true", help="spawn the host build of the firmware")
    g.add_argument("--python-mock", action="store_true", help="spawn the Python mock executor (oracle)")
    p.add_argument("--pin", help="hex SHA-256 of the gadget's SPKI")
    p.add_argument("--kid", help="client key id written over BLE")
    p.add_argument("--key", help="client key (64 hex) written over BLE")
    p.add_argument("--junit", help="write a JUnit XML report here")
    ns = p.parse_args(argv)

    proc = None
    env = dict(os.environ)
    if ns.hostsim:
        proc, add = spawn_hostsim([])
    elif ns.python_mock:
        proc, add = spawn_python_mock()
    else:
        if ns.target.startswith("tls://") and not ns.pin:
            p.error("--pin is required for a TLS target (never trust an unpinned gadget)")
        add = {"RTV_TARGET": ns.target, "RTV_PIN": ns.pin or "", "RTV_KID": ns.kid or "", "RTV_KEY": ns.key or ""}
    env.update(add)
    cmd = [sys.executable, "-m", "pytest", str(HERE / "test_conformance.py"), "-q", "-p", "no:cacheprovider",
           "-o", "asyncio_mode=auto", "-o", "asyncio_default_fixture_loop_scope=function", "-rs"]
    if ns.junit:
        cmd += ["--junitxml", ns.junit]
    try:
        return subprocess.call(cmd + pytest_args, env=env, cwd=HERE)
    finally:
        if proc:
            proc.terminate()
            proc.wait(10)


if __name__ == "__main__":
    sys.exit(main())
