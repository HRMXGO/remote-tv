"""Stand-in for the docker CLI in the Spark AI manager tests.

    python _fake_docker.py STATE_DIR inspect -f '{{.State.Running}}' rtv-inkling
    python _fake_docker.py STATE_DIR stop -t 10 rtv-inkling
    python _fake_docker.py STATE_DIR kill rtv-inkling

STATE_DIR/running means the container runs; STATE_DIR/pid is the fake server inside it, which
stop and kill end. STATE_DIR/stop-broken makes stop do nothing (a wedged daemon).
Every call is appended to STATE_DIR/calls.
"""
import os
import signal
import sys
from pathlib import Path

d = Path(sys.argv[1])
args = sys.argv[2:]
d.mkdir(parents=True, exist_ok=True)
with open(d / "calls", "a") as f:
    f.write(" ".join(args) + "\n")
running = d / "running"
verb = args[0] if args else ""

if verb == "inspect":
    if running.exists():
        print("true")
        sys.exit(0)
    print("Error: No such object: rtv-inkling", file=sys.stderr)
    sys.exit(1)

if verb in ("stop", "kill"):
    if not running.exists():
        print("Error response from daemon: No such container: rtv-inkling", file=sys.stderr)
        sys.exit(1)
    if verb == "stop" and (d / "stop-broken").exists():
        sys.exit(1)
    try:
        os.kill(int((d / "pid").read_text()), signal.SIGKILL)
    except (OSError, ValueError):
        pass
    running.unlink(missing_ok=True)
    print("rtv-inkling")
    sys.exit(0)

print(f"fake docker: unsupported {args}", file=sys.stderr)
sys.exit(2)
