#!/bin/bash
# Runs every iOS-lane test that works without Xcode:
#  1. RemoteTVCoreVerifier unit checks (+ Apple FM live planning when --fm-live is passed and the Mac has it)
#  2. Integration with the Python Samsung simulator (quick-key path, pinning, token, rate caps, REST probe)
#  3. The executor over TLS with the gadget SPKI pin (mock executor behind Tools/exec_tls_proxy.py)
#  4. Tools/typecheck.sh (app + extension against the macOS 26 SDK and a Shared stub)
# Uses only loopback and free ports; never touches a real TV, gadget or network device.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
PY="$REPO/hub/.venv/bin/python"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtv-ios-tests.XXXXXX")"
PIDS=()
cleanup() { for p in "${PIDS[@]:-}"; do kill "$p" 2>/dev/null || true; done; wait 2>/dev/null || true; rm -rf "$WORK"; }
trap cleanup EXIT

free_port() { "$PY" -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])'; }
# Sim needs base..base+197 free; pick a base whose window is very likely free.
SIM_BASE=$(( ( $(free_port) % 20000 ) + 30000 ))
EXEC_PORT=$(free_port)

echo "== starting simulator (port base $SIM_BASE), mock executor, TLS proxy ($EXEC_PORT)"
(cd "$REPO" && exec "$PY" -m sim --port-base "$SIM_BASE" >"$WORK/sim.log" 2>&1) & PIDS+=($!)
(cd "$REPO/hub" && exec "$PY" -m remotetv_exec --mock --socket "$WORK/exec.sock" >"$WORK/exec.log" 2>&1) & PIDS+=($!)
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 30 -subj "/CN=rtvg-test" \
  -keyout "$WORK/key.pem" -out "$WORK/cert.pem" >/dev/null 2>&1
PIN=$(openssl x509 -in "$WORK/cert.pem" -pubkey -noout | openssl pkey -pubin -outform der | shasum -a 256 | cut -d' ' -f1)
for _ in $(seq 1 50); do [ -S "$WORK/exec.sock" ] && break; sleep 0.1; done
"$PY" "$HERE/Tools/exec_tls_proxy.py" --port "$EXEC_PORT" --unix "$WORK/exec.sock" \
  --cert "$WORK/cert.pem" --key "$WORK/key.pem" >"$WORK/proxy.log" 2>&1 & PIDS+=($!)
for _ in $(seq 1 50); do curl -s "http://127.0.0.1:$SIM_BASE/_sim/state" >/dev/null && break; sleep 0.1; done
sleep 0.3

# The real system prompt (hub/remotetv/ai/prompt.py) for the optional --fm-live measurement.
(cd "$REPO/hub" && "$PY" -c 'from remotetv.ai.prompt import SYSTEM_PROMPT; import sys; sys.stdout.write(SYSTEM_PROMPT)') >"$WORK/system.txt"

echo "== RemoteTVCoreVerifier"
(cd "$HERE/RemoteTVCore" && swift build -q --product RemoteTVCoreVerifier)
"$(cd "$HERE/RemoteTVCore" && swift build --show-bin-path)/RemoteTVCoreVerifier" \
  --sim-base "$SIM_BASE" --exec-tls "$EXEC_PORT" --exec-pin "$PIN" --system-file "$WORK/system.txt" "$@"

echo "== typecheck"
"$HERE/Tools/typecheck.sh"
