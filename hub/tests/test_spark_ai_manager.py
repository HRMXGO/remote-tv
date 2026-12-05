"""deploy/spark/rtv-ai-manager.py against a fake model server and a fake docker CLI (no GPU)."""
import importlib.util
import json
import os
import shlex
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "deploy/spark/rtv-ai-manager.py"
HERE = Path(__file__).resolve().parent
FAKE_VLLM = HERE / "_fake_vllm.py"
FAKE_DOCKER = HERE / "_fake_docker.py"
PY = sys.executable
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def _load():
    spec = importlib.util.spec_from_file_location("rtv_ai_manager", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


M = _load()


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def call(url: str, method: str = "GET"):
    req = urllib.request.Request(url, method=method, data=b"" if method == "POST" else None)
    try:
        with HTTP.open(req, timeout=5) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def until(pred, timeout: float = 10.0, step: float = 0.05):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        v = pred()
        if v:
            return v
        time.sleep(step)
    raise AssertionError(f"timed out after {timeout} s")


def gone(pid: int) -> bool:
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return True
    return False


class Rig:
    def __init__(self, tmp_path: Path):
        self.tmp = tmp_path
        self.docker_dir = tmp_path / "docker"
        self.docker_dir.mkdir()
        self.spawn_log = tmp_path / "spawns"
        self.model_port = free_port()
        self.svc = None
        self.standalone: list[subprocess.Popen] = []

    def argv(self, serve: str = "", port: int = 0, **kw) -> list[str]:
        opts = dict(idle_min=5, poll_s=0.05, term_timeout_s=1, docker_stop_s=1, docker_wait_s=1,
                    retry_after_s=30, ready_timeout_s=20)
        opts.update(kw)
        argv = ["--model-dir", str(self.tmp / "Inkling-2-Mini"),
                "--serve-cmd", f"{shlex.quote(PY)} {shlex.quote(str(FAKE_VLLM))} "
                               f"--spawn-log {shlex.quote(str(self.spawn_log))} {serve}",
                "--host", "127.0.0.1", "--port", str(port), "--model-port", str(self.model_port),
                "--docker", f"{shlex.quote(PY)} {shlex.quote(str(FAKE_DOCKER))} "
                            f"{shlex.quote(str(self.docker_dir))}"]
        for k, v in opts.items():
            argv += ["--" + k.replace("_", "-"), str(v)]
        return argv

    def start(self, serve: str = "", **kw):
        self.svc = M.Service(M.parse_args(self.argv(serve, **kw)), threading.Event()).start()
        self.base = f"http://127.0.0.1:{self.svc.srv.server_address[1]}"
        return self.svc.mgr

    def wake(self) -> dict:
        code, body = call(self.base + "/wake", "POST")
        assert code == 200
        return body

    def status(self) -> dict:
        code, body = call(self.base + "/status")
        assert code == 200
        return body

    def ready(self, timeout: float = 10.0) -> dict:
        return until(lambda: (s := self.status())["state"] == "ready" and s, timeout)

    def spawned(self) -> list[int]:
        if not self.spawn_log.exists():
            return []
        return [int(line.split()[0]) for line in self.spawn_log.read_text().splitlines()]

    def docker_calls(self) -> list[str]:
        f = self.docker_dir / "calls"
        return f.read_text().splitlines() if f.exists() else []

    def serve_standalone(self, *flags: str) -> subprocess.Popen:
        """A model server the manager did not start (left from before, or someone else's)."""
        p = subprocess.Popen([PY, str(FAKE_VLLM), "--delay", "0", *flags, "model"],
                             env=dict(os.environ, RTV_HOST="127.0.0.1", RTV_PORT=str(self.model_port)),
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.standalone.append(p)
        until(lambda: M.http_get(f"http://127.0.0.1:{self.model_port}/v1/models", 1)[0] == 200)
        return p

    def chat(self) -> None:
        req = urllib.request.Request(f"http://127.0.0.1:{self.model_port}/v1/chat/completions",
                                     data=b"{}", method="POST")
        HTTP.open(req, timeout=5).read()

    def close(self) -> None:
        if self.svc is not None:
            self.svc.stop()
        for p in self.standalone:
            if p.poll() is None:
                p.kill()
                p.wait(5)
        for pid in self.spawned():
            if not gone(pid):
                os.kill(pid, signal.SIGKILL)


@pytest.fixture
def rig(tmp_path):
    r = Rig(tmp_path)
    yield r
    r.close()


def test_parse_metrics():
    text = ('# HELP vllm:num_requests_running Number of requests in model execution batches.\n'
            'vllm:num_requests_running{engine="0",model_name="inkling-2-mini"} 1.0\n'
            'vllm:num_requests_waiting{engine="0",model_name="inkling-2-mini"} 0.0\n'
            'vllm:request_success_total{finished_reason="stop",model_name="inkling-2-mini"} 7.0\n'
            'vllm:request_success_total{finished_reason="length",model_name="inkling-2-mini"} 2.0\n'
            'vllm:prompt_tokens_total{model_name="inkling-2-mini"} 1.5e3\n'
            'python_gc_objects_collected_total{generation="0"} 99.0\n')
    assert M.parse_metrics(text) == (1.0, 1509.0)
    assert M.parse_metrics("python_gc_objects_collected_total 3\n") is None


def test_wake_goes_off_starting_ready_and_is_idempotent(rig):
    rig.start(serve="--delay 0.5")
    s = rig.status()
    assert s["state"] == "off" and set(s) == {"state", "since", "detail"}
    time.sleep(0.3)
    assert rig.spawned() == []                    # /status has no side effects
    w = rig.wake()
    assert w["state"] == "starting"
    assert rig.wake()["state"] == "starting"      # a second wake while loading starts nothing
    r = rig.ready()
    assert r["since"] >= w["since"] and "took" in r["detail"]
    assert rig.wake()["state"] == "ready"
    assert len(rig.spawned()) == 1
    assert call(rig.base + "/nope")[0] == 404


def test_idle_unload_counts_model_requests_as_activity(rig):
    mgr = rig.start(serve="--delay 0.1", idle_min=0.02)      # 1.2 s
    rig.wake()
    rig.ready()
    pid = rig.spawned()[0]
    end = time.monotonic() + 2.5
    while time.monotonic() < end:                 # someone using the AI: model requests, no /wake
        rig.chat()
        time.sleep(0.2)
        assert rig.status()["state"] == "ready"
    off = until(lambda: (s := rig.status())["state"] == "off" and "idle" in s["detail"] and s,
                timeout=5)
    assert gone(pid) and mgr.last_stop == "term"


def test_failure_reports_log_tail_and_does_not_restart_at_once(rig):
    rig.start(serve="--delay 0.1 --fail", retry_after_s=1.5)
    rig.wake()
    f = until(lambda: (s := rig.status())["state"] == "failed" and s)
    assert "CUDA out of memory" in f["detail"] and "(3)" in f["detail"]
    assert rig.wake()["state"] == "failed"        # within 30 s (here 1.5 s): no restart loop
    time.sleep(0.3)
    assert len(rig.spawned()) == 1
    until(lambda: time.time() >= f["since"] + 2.6, timeout=5)
    assert rig.wake()["state"] == "starting"
    until(lambda: len(rig.spawned()) == 2)


def test_ready_timeout_fails_and_stops_the_server(rig):
    rig.start(serve="--delay 30", ready_timeout_s=1)
    rig.wake()
    f = until(lambda: (s := rig.status())["state"] == "failed" and s, timeout=8)
    assert "not ready after 1 s" in f["detail"]
    assert until(lambda: gone(rig.spawned()[0]), timeout=5)


def test_adopts_a_running_rtv_inkling_container(rig):
    server = rig.serve_standalone("--docker-dir", str(rig.docker_dir))
    mgr = rig.start(idle_min=0.02)
    s = rig.status()
    assert s["state"] == "ready" and "adopted" in s["detail"]
    off = until(lambda: (s := rig.status())["state"] == "off" and "idle" in s["detail"] and s,
                timeout=6)
    assert "stop -t 1 rtv-inkling" in rig.docker_calls()
    assert server.wait(5) is not None and mgr.last_stop == "docker"
    assert rig.spawned() == []


def test_external_server_is_never_stopped(rig):
    server = rig.serve_standalone()
    rig.start(idle_min=0.01)
    s = rig.status()
    assert s["state"] == "ready" and "not started by this manager" in s["detail"]
    time.sleep(1.5)                               # well past the idle time
    assert rig.wake()["state"] == "ready"
    assert server.poll() is None
    assert not [c for c in rig.docker_calls() if c.startswith(("stop", "kill"))]
    server.terminate()
    server.wait(5)
    until(lambda: rig.status()["state"] == "off", timeout=5)
    assert rig.wake()["state"] == "starting"      # gone: now we load our own
    rig.ready()
    assert len(rig.spawned()) == 1


def test_stop_escalates_to_docker_stop(rig):
    mgr = rig.start(serve=f"--delay 0.1 --ignore-term --docker-dir {rig.docker_dir}")
    rig.wake()
    rig.ready()
    t0 = time.monotonic()
    assert mgr.stop_model("test") == "docker"     # SIGTERM ignored; docker stop ends it
    assert time.monotonic() - t0 < 5
    assert gone(rig.spawned()[0]) and "stop -t 1 rtv-inkling" in rig.docker_calls()
    assert rig.status()["state"] == "off"


def test_stop_escalates_to_sigkill(rig):
    mgr = rig.start(serve="--delay 0.1 --ignore-term")     # no container: docker stop can't help
    rig.wake()
    rig.ready()
    t0 = time.monotonic()
    assert mgr.stop_model("test") == "kill"
    assert time.monotonic() - t0 < 6
    assert gone(rig.spawned()[0])


def test_wake_while_unloading_loads_again(rig):
    rig.start(serve="--delay 0.1 --ignore-term", idle_min=0.02)   # unload takes ~2 s
    rig.wake()
    rig.ready()
    until(lambda: rig.status()["detail"] == "unloading the model", timeout=5)
    assert rig.wake()["state"] == "starting"
    until(lambda: len(rig.spawned()) == 2, timeout=8)
    rig.ready()


def test_waits_for_the_tailscale_ip(monkeypatch):
    answers = iter(["", "", "100.64.0.9"])
    monkeypatch.setattr(M, "tailscale_ip", lambda: next(answers))
    assert M.wait_for_host(threading.Event(), every_s=0.01) == "100.64.0.9"
    stop = threading.Event()
    stop.set()
    assert M.wait_for_host(stop) == ""


def test_cli_runs_and_sigterm_unloads_the_model(rig):
    port = free_port()
    p = subprocess.Popen([PY, str(SCRIPT), *rig.argv("--delay 0.1", port=port)],
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        base = f"http://127.0.0.1:{port}"
        until(lambda: _try_status(base))
        assert call(base + "/wake", "POST")[1]["state"] == "starting"
        until(lambda: call(base + "/status")[1]["state"] == "ready")
        pid = rig.spawned()[0]
        p.send_signal(signal.SIGTERM)
        assert p.wait(15) == 0
        assert until(lambda: gone(pid), timeout=5)
        out = p.stdout.read()
        assert "ready after" in out and "unloaded (term)" in out
    finally:
        if p.poll() is None:
            p.kill()
            p.wait(5)


def _try_status(base: str) -> bool:
    try:
        return call(base + "/status")[0] == 200
    except OSError:
        return False
