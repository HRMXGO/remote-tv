#!/usr/bin/env bash
# Everything that can be verified without hardware, in order of speed.
#   firmware/esp32s3/tools/check.sh            (from anywhere)
set -euo pipefail
FW="$(cd "$(dirname "$0")/.." && pwd)"
REPO="$(cd "$FW/../.." && pwd)"
PY="$REPO/hub/.venv/bin/python"
cd "$FW"
echo "== native unit tests (pure core)";            pio test -e native
echo "== host build of the firmware";              pio run -e hostsim
echo "== conformance vs the Python oracle";        "$PY" conformance/run_conformance.py --python-mock
echo "== conformance vs hostsim (TLS + auth)";     "$PY" conformance/run_conformance.py --hostsim
echo "== ESP32-S3 firmware build";                 pio run -e esp32-s3-devkitc-1
