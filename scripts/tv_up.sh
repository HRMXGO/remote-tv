#!/usr/bin/env bash
# Run the hub on this Mac against the REAL Samsung TV over Wi-Fi (no Pi, no executor).
#
#   scripts/tv_up.sh 192.168.1.50     # first time: makes hub/config.toml for this TV, then starts
#   scripts/tv_up.sh                  # later: starts with hub/config.toml as it is
#   scripts/tv_up.sh --pair           # also open a pairing window (to add another phone)
# Cloud AI: export ANTHROPIC_API_KEY=... before running. Stop with Ctrl-C.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
PY="$ROOT/hub/.venv/bin/python"
CFG="$ROOT/hub/config.toml"
TV_IP=""; EXTRA=()
for a in "$@"; do
  case "$a" in
    --pair) EXTRA+=(--pair) ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    [0-9]*.[0-9]*.[0-9]*.[0-9]*) TV_IP="$a" ;;
    *) echo "unknown option $a (give the TV's IP address, e.g. 192.168.1.50)" >&2; exit 2 ;;
  esac
done

[ -x "$PY" ] || { echo "Python venv missing: python3 -m venv hub/.venv && hub/.venv/bin/pip install -r hub/requirements.txt" >&2; exit 1; }
if [ ! -f "$CFG" ]; then
  [ -n "$TV_IP" ] || { echo "First run: give the TV's IP address, e.g.  scripts/tv_up.sh 192.168.1.50" >&2; exit 2; }
  cp "$ROOT/hub/config.example.toml" "$CFG"
  echo "Created hub/config.toml (edit it later for MAC addresses, inputs, AI)."
fi
if [ -n "$TV_IP" ]; then
  sed -i.bak "s|^host = \"[^\"]*\"|host = \"$TV_IP\"|" "$CFG" && rm -f "$CFG.bak"
fi
HOST=$(sed -n 's/^host = "\([^"]*\)".*/\1/p' "$CFG" | head -1)
echo "TV: $HOST"

# Quick reachability check: the TV answers on port 8001 only while it is on.
if ! "$PY" - "$HOST" <<'EOF'
import json, sys, urllib.request
try:
    with urllib.request.urlopen(f"http://{sys.argv[1]}:8001/api/v2/", timeout=3) as r:
        d = json.load(r).get("device", {})
    print(f"TV found: {d.get('name') or d.get('modelName') or 'Samsung TV'} "
          f"(model {d.get('modelName', '?')}, Wi-Fi MAC {d.get('wifiMac', '?')}, power {d.get('PowerState', '?')})")
except Exception as e:
    print(f"Can't reach the TV at {sys.argv[1]}:8001 ({e}).")
    sys.exit(1)
EOF
then
  echo "Check: the TV is ON, on the same Wi-Fi as this Mac, and the IP is right"
  echo "(TV: Settings > General > Network > Network Status > IP Settings). Starting the hub anyway."
fi
echo
echo "Watch the TV: the first time, it asks to allow \"RemoteTV Hub\". Choose Allow."
echo
cd "$ROOT/hub"
exec "$PY" -m remotetv --config "$CFG" ${EXTRA[@]+"${EXTRA[@]}"}
