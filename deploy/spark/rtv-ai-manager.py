#!/usr/bin/env python3
"""Remote TV AI manager for the DGX Spark: loads Inkling-2-Mini on demand, unloads it when idle.

The hub (or the phone) calls this when someone opens the remote:

  POST /wake    -> 200 {"state": "off|starting|ready|failed", "since": <unix s>, "detail": "..."}
                   Idempotent. Starts the model server if it isn't running and resets the idle timer.
  GET  /status  -> the same JSON, no side effects.

The model server itself (vLLM, started by scripts/serve_inkling.sh) keeps serving on
http://<tailscale-ip>:8000/v1 as model "inkling-2-mini". This manager binds to the Tailscale IP
only. Python standard library only (DGX OS ships Python 3.12). Logs go to stdout (journald).

  rtv-ai-manager.py --model-dir /path/to/Inkling-2-Mini [--serve-cmd scripts/serve_inkling.sh]
                    [--host 100.x.y.z] [--port 8090] [--model-port 8000] [--idle-min 30]
                    [--ready-timeout-s 900]

Activity that keeps the model loaded: /wake calls, and vLLM's /metrics showing requests
(running or waiting requests, or request/token counters going up). After --idle-min without
activity the model server is stopped: SIGTERM to its process group, then `docker stop
rtv-inkling`, then SIGKILL, each with a timeout.

A server already answering on the model port when the manager starts is adopted if the
rtv-inkling container is running (the manager may unload it), otherwise it is treated as
external and never stopped.
"""
from __future__ import annotations

import argparse
import collections
import json
import os
import shlex
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

OFF, STARTING, READY, FAILED = "off", "starting", "ready", "failed"
MANAGED, ADOPTED, EXTERNAL = "managed", "adopted", "external"

# vLLM Prometheus series that mean "someone is using the model". Gauges: > 0 is activity.
# Counters: any increase is activity. Missing series are ignored (older/newer vLLM).
GAUGES = ("vllm:num_requests_running", "vllm:num_requests_waiting")
COUNTERS = ("vllm:request_success_total", "vllm:prompt_tokens_total",
            "vllm:generation_tokens_total", "vllm:e2e_request_latency_seconds_count")

_NO_PROXY = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def log(msg: str) -> None:
    print(f"rtv-ai: {msg}", flush=True)


def http_get(url: str, timeout: float) -> tuple[int, bytes]:
    """(status, body); status 0 when nothing answered."""
    try:
        with _NO_PROXY.open(url, timeout=timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, b""
    except (OSError, ValueError):
        return 0, b""


def parse_metrics(text: str) -> tuple[float, float] | None:
    """(in-flight requests, sum of activity counters) from Prometheus text; None if no vLLM series."""
    inflight = counters = 0.0
    seen = False
    for line in text.splitlines():
        if not line or line[0] == "#":
            continue
        name = line.split("{", 1)[0].split(" ", 1)[0]
        if name in GAUGES or name in COUNTERS:
            try:
                value = float(line.rsplit(" ", 1)[1])
            except (IndexError, ValueError):
                continue
            seen = True
            if name in GAUGES:
                inflight += value
            else:
                counters += value
    return (inflight, counters) if seen else None


def tailscale_ip() -> str:
    try:
        out = subprocess.run(["tailscale", "ip", "-4"], capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.SubprocessError):
        return ""
    lines = out.stdout.split()
    return lines[0] if out.returncode == 0 and lines else ""


class Manager:
    """State machine plus the supervisor loop. HTTP handlers only call wake()/status()."""

    def __init__(self, a: argparse.Namespace):
        self.a = a
        self.host = a.host
        self.models_url = f"http://{a.host}:{a.model_port}/v1/models"
        self.metrics_url = f"http://{a.host}:{a.model_port}/metrics"
        self.idle_s = a.idle_min * 60.0
        self.lock = threading.Lock()
        self.kick = threading.Event()        # wakes the supervisor early (a /wake arrived)
        self.quit = threading.Event()
        self.state, self.since, self.detail = OFF, time.time(), "not loaded"
        self.mode: str | None = None         # MANAGED (our child), ADOPTED (container), EXTERNAL
        self.proc: subprocess.Popen | None = None
        self.start_t = 0.0                    # monotonic, when the current load began
        self.last_activity = time.monotonic()
        self.restart_pending = False          # a /wake arrived while we were unloading
        self.stopping = False
        self.tail: collections.deque[str] = collections.deque(maxlen=40)
        self.tail_lock = threading.Lock()
        self.pump: threading.Thread | None = None
        self.metrics_last: float | None = None
        self.next_metrics = self.next_health = 0.0
        self.misses = 0
        self.spawns = 0
        self.last_stop = ""                   # how the last stop ended: term | docker | kill | ...

    # ---------------------------------------------------------------- state (lock held)
    def _set(self, state: str, detail: str) -> None:
        if state != self.state:
            log(f"{self.state} -> {state}: {detail}")
            self.since = time.time()
        self.state, self.detail = state, detail

    def _view(self) -> dict:
        detail = self.detail
        if self.state == STARTING and not self.stopping:
            detail = f"{detail} ({int(time.monotonic() - self.start_t)} s so far)"
        return {"state": self.state, "since": int(self.since), "detail": detail}

    # ---------------------------------------------------------------- HTTP-facing
    def status(self) -> dict:
        with self.lock:
            return self._view()

    def wake(self) -> dict:
        with self.lock:
            self.last_activity = time.monotonic()
            if self.stopping:
                if not self.restart_pending:
                    log("wake while unloading: will load again")
                self.restart_pending = True
                self.start_t = time.monotonic()
                self._set(STARTING, "loading the model again")
            elif self.state == OFF or (
                    self.state == FAILED and time.time() - self.since >= self.a.retry_after_s):
                self.start_t = time.monotonic()
                self._set(STARTING, "loading the model")
            view = self._view()
        self.kick.set()
        return view

    # ---------------------------------------------------------------- docker helpers
    def _docker(self, *args: str, timeout: float = 20) -> subprocess.CompletedProcess | None:
        try:
            return subprocess.run([*shlex.split(self.a.docker), *args], capture_output=True,
                                  text=True, timeout=timeout)
        except (OSError, subprocess.SubprocessError) as e:
            log(f"docker {args[0]}: {e}")
            return None

    def container_running(self) -> bool:
        r = self._docker("inspect", "-f", "{{.State.Running}}", self.a.container)
        return bool(r and r.returncode == 0 and r.stdout.strip() == "true")

    # ---------------------------------------------------------------- start / stop
    def _pump(self, proc: subprocess.Popen) -> None:
        """Copy the child's output to our stdout (journald) and keep the last lines."""
        assert proc.stdout is not None
        try:
            for raw in proc.stdout:
                line = raw.rstrip("\r\n").rsplit("\r", 1)[-1]  # progress bars: last redraw only
                if line.strip():
                    with self.tail_lock:
                        self.tail.append(line)
                    print(f"[vllm] {line}", flush=True)
        except (OSError, ValueError):
            pass

    def _spawn(self) -> None:
        cmd = [*shlex.split(self.a.serve_cmd), self.a.model_dir]
        env = dict(os.environ, RTV_HOST=self.host, RTV_PORT=str(self.a.model_port),
                   RTV_CONTAINER=self.a.container, PYTHONUNBUFFERED="1")
        with self.tail_lock:
            self.tail.clear()
        self.metrics_last = None
        log("starting: " + " ".join(shlex.quote(c) for c in cmd))
        try:
            proc = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, errors="replace",
                                    env=env, start_new_session=True)
        except OSError as e:
            with self.lock:
                self._set(FAILED, f"could not start the model server: {e}")
            return
        self.spawns += 1
        self.pump = threading.Thread(target=self._pump, args=(proc,), name="rtv-ai-log", daemon=True)
        self.pump.start()
        with self.lock:
            self.proc, self.mode = proc, MANAGED

    def _tail_lines(self, n: int) -> list[str]:
        with self.tail_lock:
            return list(self.tail)[-n:]

    def _tail_text(self, n: int = 3, limit: int = 300) -> str:
        lines = [ln.strip() for ln in self._tail_lines(n)]
        text = " | ".join(lines)
        return text if len(text) <= limit else "..." + text[-limit:]

    def _killpg(self, proc: subprocess.Popen, sig: int) -> None:
        try:
            os.killpg(proc.pid, sig)
        except (ProcessLookupError, PermissionError):
            pass

    def _wait(self, proc: subprocess.Popen, timeout: float) -> bool:
        try:
            proc.wait(timeout=timeout)
            return True
        except subprocess.TimeoutExpired:
            return False

    def stop_model(self, reason: str) -> str:
        """Unload. Returns how it ended. Never touches an external server."""
        with self.lock:
            proc, mode = self.proc, self.mode
            if mode == EXTERNAL:
                return "external"
            self.stopping = True
            self._set(OFF, "unloading the model")
        log(f"unloading ({reason})")
        how = "none"
        try:
            if proc is not None and proc.poll() is None:
                self._killpg(proc, signal.SIGTERM)
                how = "term"
                if not self._wait(proc, self.a.term_timeout_s):
                    log(f"no exit {self.a.term_timeout_s:g} s after SIGTERM: docker stop")
                    how = "docker"
                    self._docker("stop", "-t", str(int(self.a.docker_stop_s)), self.a.container,
                                 timeout=self.a.docker_stop_s + 30)
                    if not self._wait(proc, self.a.docker_wait_s):
                        log("still running after docker stop: SIGKILL")
                        how = "kill"
                        self._killpg(proc, signal.SIGKILL)
                        self._wait(proc, 10)
            # Adopted container, or the docker CLI died while the container kept running.
            if self.container_running():
                how = "docker" if how in ("none", "term") else how
                self._docker("stop", "-t", str(int(self.a.docker_stop_s)), self.a.container,
                             timeout=self.a.docker_stop_s + 30)
                if self.container_running():
                    how = "docker-kill"
                    self._docker("kill", self.a.container)
        finally:
            with self.lock:
                self.proc, self.mode, self.stopping = None, None, False
                self.last_stop = how
                if self.restart_pending:
                    self.restart_pending = False   # state is already STARTING; supervisor spawns
                else:
                    self._set(OFF, reason)
        log(f"unloaded ({how})")
        return how

    # ---------------------------------------------------------------- supervisor
    def adopt_existing(self) -> None:
        """At start: adopt the rtv-inkling container, or note an external server."""
        code, _ = http_get(self.models_url, timeout=3)
        running = self.container_running()
        with self.lock:
            if running:
                self.mode = ADOPTED
                self.start_t = time.monotonic()
                self.last_activity = time.monotonic()
                if code == 200:
                    self._set(READY, f"adopted the running {self.a.container} container")
                else:
                    self._set(STARTING, f"adopted the {self.a.container} container while it loads")
            elif code == 200:
                self.mode = EXTERNAL
                self._set(READY, "a model server not started by this manager is running")
        if self.mode:
            log(f"found an existing server: {self.mode}")

    def _check_metrics(self) -> None:
        code, body = http_get(self.metrics_url, timeout=3)
        if code != 200:
            return
        parsed = parse_metrics(body.decode("utf-8", "replace"))
        if parsed is None:
            return
        inflight, counters = parsed
        active = inflight > 0 or (self.metrics_last is not None and counters > self.metrics_last)
        self.metrics_last = counters
        if active:
            with self.lock:
                self.last_activity = time.monotonic()

    def tick(self) -> None:
        now = time.monotonic()
        with self.lock:
            if self.stopping:                    # an unload owns the process right now
                return
            state, mode, proc = self.state, self.mode, self.proc

        if state == STARTING and mode is None:
            self._spawn()
            return

        if mode == MANAGED and proc is not None and proc.poll() is not None:
            rc = proc.returncode
            if self.pump is not None:
                self.pump.join(timeout=2)        # let the log pump drain the last lines
            tail = self._tail_text()
            with self.lock:
                self.proc, self.mode = None, None
                if state == STARTING:
                    self._set(FAILED, f"model server exited ({rc}) before it was ready: {tail}")
                else:
                    self._set(FAILED, f"model server stopped ({rc}): {tail}")
            log("last output:\n  " + "\n  ".join(self._tail_lines(20)))
            return

        if mode == ADOPTED and now >= self.next_health:
            self.next_health = now + 5 * self.a.poll_s
            if not self.container_running():
                with self.lock:
                    self.mode = None
                    self._set(FAILED if state == STARTING else OFF,
                              f"the {self.a.container} container stopped")
                return

        if state == STARTING:
            if http_get(self.models_url, timeout=3)[0] == 200:
                took = time.monotonic() - self.start_t
                with self.lock:
                    self.last_activity = time.monotonic()
                    self._set(READY, f"Inkling-2-Mini is loaded (took {int(took)} s)")
                log(f"ready after {took:.0f} s")
            elif now - self.start_t > self.a.ready_timeout_s:
                tail = self._tail_text()
                self.stop_model("load timed out")
                with self.lock:
                    self._set(FAILED, f"not ready after {self.a.ready_timeout_s:g} s: {tail}")
            return

        if state == READY and mode == EXTERNAL and now >= self.next_health:
            self.next_health = now + 5 * self.a.poll_s
            if http_get(self.models_url, timeout=3)[0] == 200:
                self.misses = 0
            else:
                self.misses += 1
                if self.misses >= 3:
                    self.misses = 0
                    with self.lock:
                        self.mode = None
                        self._set(OFF, "the external model server went away")
            return

        if state == READY and mode in (MANAGED, ADOPTED):
            if now >= self.next_metrics:
                self.next_metrics = now + 5 * self.a.poll_s
                self._check_metrics()
            with self.lock:
                idle = time.monotonic() - self.last_activity
            if idle >= self.idle_s:
                self.stop_model(f"unloaded after {self.a.idle_min:g} min idle")

    def run(self) -> None:
        while not self.quit.is_set():
            try:
                self.tick()
            except Exception as e:  # keep supervising whatever happens
                log(f"supervisor error: {e!r}")
            self.kick.wait(self.a.poll_s)
            self.kick.clear()

    def shutdown(self) -> None:
        self.quit.set()
        self.kick.set()
        with self.lock:
            mode = self.mode
        if mode in (MANAGED, ADOPTED):
            self.stop_model("manager stopped")


def make_handler(mgr: Manager):
    class Handler(BaseHTTPRequestHandler):
        server_version = "rtv-ai-manager"

        def _send(self, code: int, obj: dict) -> None:
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path.split("?", 1)[0] == "/status":
                self._send(200, mgr.status())
            else:
                self._send(404, {"error": "not found"})

        def do_POST(self):
            try:
                n = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                n = 0
            if 0 < n <= 65536:
                self.rfile.read(n)
            if self.path.split("?", 1)[0] == "/wake":
                view = mgr.wake()
                log(f"wake from {self.client_address[0]}: {view['state']}")
                self._send(200, view)
            else:
                self._send(404, {"error": "not found"})

        def log_message(self, fmt, *args):  # /wake is logged above; /status stays quiet
            pass

    return Handler


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    here = Path(__file__).resolve().parent
    default_serve = next((str(p) for p in (here / "serve_inkling.sh",
                                           here.parents[1] / "scripts/serve_inkling.sh")
                          if p.is_file()), "serve_inkling.sh")
    p = argparse.ArgumentParser(description="Load Inkling-2-Mini on demand, unload it when idle.")
    p.add_argument("--model-dir", required=True, help="model weights, passed to --serve-cmd")
    p.add_argument("--serve-cmd", default=default_serve,
                   help="command that serves the model; the model dir is appended (default: %(default)s)")
    p.add_argument("--host", default=None, help="bind address (default: `tailscale ip -4`, waited for)")
    p.add_argument("--port", type=int, default=8090)
    p.add_argument("--model-port", type=int, default=8000)
    p.add_argument("--idle-min", type=float, default=30.0, help="unload after this long without use")
    p.add_argument("--ready-timeout-s", type=float, default=900.0,
                   help="give up loading after this long (the first start may pull the image)")
    p.add_argument("--retry-after-s", type=float, default=30.0,
                   help="after a failure, /wake does not restart for this long")
    p.add_argument("--container", default=os.environ.get("RTV_CONTAINER", "rtv-inkling"))
    p.add_argument("--docker", default="docker", help="docker CLI command")
    p.add_argument("--term-timeout-s", type=float, default=30.0, help="wait after SIGTERM")
    p.add_argument("--docker-stop-s", type=float, default=10.0, help="`docker stop -t` grace")
    p.add_argument("--docker-wait-s", type=float, default=15.0, help="wait after docker stop")
    p.add_argument("--poll-s", type=float, default=1.0, help="supervisor tick")
    return p.parse_args(argv)


def wait_for_host(quit: threading.Event, every_s: float = 5.0) -> str:
    """At boot tailscaled may not have an address yet: wait for it instead of crashing."""
    tries = 0
    while not quit.is_set():
        ip = tailscale_ip()
        if ip:
            return ip
        if tries % 12 == 0:
            log("waiting for the Tailscale IP (is tailscaled up?)")
        tries += 1
        quit.wait(every_s)
    return ""


def bind(host: str, port: int, handler, quit: threading.Event,
         every_s: float = 5.0) -> ThreadingHTTPServer | None:
    tries = 0
    while not quit.is_set():
        try:
            srv = ThreadingHTTPServer((host, port), handler)
            srv.daemon_threads = True
            return srv
        except OSError as e:
            if tries % 12 == 0:
                log(f"cannot bind {host}:{port} yet ({e}); retrying")
            tries += 1
            quit.wait(every_s)
    return None


class Service:
    """The HTTP server and the supervisor thread around one Manager."""

    def __init__(self, a: argparse.Namespace, quit: threading.Event):
        self.a, self.mgr, self.srv, self.sup = a, Manager(a), None, None
        self.srv = bind(a.host, a.port, make_handler(self.mgr), quit)

    def start(self) -> "Service":
        assert self.srv is not None
        self.mgr.adopt_existing()
        threading.Thread(target=self.srv.serve_forever, name="rtv-ai-http", daemon=True).start()
        self.sup = threading.Thread(target=self.mgr.run, name="rtv-ai-supervisor", daemon=True)
        self.sup.start()
        a = self.a
        log(f"listening on http://{a.host}:{self.srv.server_address[1]} (model {a.model_dir}, "
            f"port {a.model_port}, idle {a.idle_min:g} min)")
        return self

    def stop(self) -> None:
        """Stop answering, stop supervising, then unload a model we own."""
        a = self.a
        if self.srv is not None:
            self.srv.shutdown()
        self.mgr.quit.set()
        self.mgr.kick.set()
        if self.sup is not None:   # it may be in the middle of an unload: let that finish
            self.sup.join(timeout=a.term_timeout_s + a.docker_stop_s + a.docker_wait_s + 60)
        self.mgr.shutdown()
        if self.srv is not None:
            self.srv.server_close()


def main(argv: list[str] | None = None) -> int:
    a = parse_args(argv)
    quit = threading.Event()
    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, lambda *_: quit.set())
    if not a.host:
        a.host = wait_for_host(quit)
        if not a.host:
            return 0
    svc = Service(a, quit)
    if svc.srv is None:
        return 0
    svc.start()
    while not quit.wait(3600):
        pass
    log("stopping")
    svc.stop()
    log("stopped")
    return 0


if __name__ == "__main__":
    sys.exit(main())
