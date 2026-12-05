"""Stand-in for scripts/serve_inkling.sh in the Spark AI manager tests (no GPU, no docker).

    python _fake_vllm.py [--delay S] [--fail] [--ignore-term] [--docker-dir D] [--spawn-log F] MODEL_DIR

Like vLLM it opens its port only once "loaded" (after --delay), then answers GET /v1/models and
GET /metrics (Prometheus text with vLLM's series) and counts POST /v1/chat/completions.
Host and port come from RTV_HOST / RTV_PORT, as serve_inkling.sh reads them.
--docker-dir makes it pretend to be the rtv-inkling container (see _fake_docker.py).
"""
import argparse
import json
import os
import signal
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument("--delay", type=float, default=0.3)
p.add_argument("--fail", action="store_true")
p.add_argument("--ignore-term", action="store_true")
p.add_argument("--docker-dir")
p.add_argument("--spawn-log")
p.add_argument("model_dir")
a = p.parse_args()

def on_term(*_):
    # docker run proxies SIGTERM to the server; with --rm the container is then gone
    if a.docker_dir:
        (Path(a.docker_dir) / "running").unlink(missing_ok=True)
    print("fake vllm: SIGTERM, exiting", flush=True)
    os._exit(0)


signal.signal(signal.SIGTERM, signal.SIG_IGN if a.ignore_term else on_term)
if a.spawn_log:
    with open(a.spawn_log, "a") as f:
        f.write(f"{os.getpid()} {a.model_dir}\n")
if a.docker_dir:
    d = Path(a.docker_dir)
    d.mkdir(parents=True, exist_ok=True)
    (d / "pid").write_text(str(os.getpid()))
    (d / "running").touch()

host, port = os.environ.get("RTV_HOST", "127.0.0.1"), int(os.environ["RTV_PORT"])
print(f"fake vllm: loading {a.model_dir} for http://{host}:{port}", flush=True)
time.sleep(a.delay)
if a.fail:
    print("Loading safetensors checkpoint shards: 100%", flush=True)
    print("ERROR: CUDA out of memory. Tried to allocate 20.00 GiB", flush=True)
    sys.exit(3)

served = {"n": 0}


class H(BaseHTTPRequestHandler):
    def _send(self, code, body, ctype="application/json"):
        data = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/v1/models":
            self._send(200, json.dumps({"object": "list", "data": [{"id": "inkling-2-mini"}]}))
        elif self.path == "/metrics":
            self._send(200, "# HELP vllm:num_requests_running Number of requests running.\n"
                            "# TYPE vllm:num_requests_running gauge\n"
                            'vllm:num_requests_running{model_name="inkling-2-mini"} 0.0\n'
                            'vllm:num_requests_waiting{model_name="inkling-2-mini"} 0.0\n'
                            "# TYPE vllm:request_success_total counter\n"
                            'vllm:request_success_total{finished_reason="stop",model_name="inkling-2-mini"} '
                            f"{float(served['n'])}\n", "text/plain")
        else:
            self._send(404, "{}")

    def do_POST(self):
        self.rfile.read(int(self.headers.get("Content-Length") or 0))
        served["n"] += 1
        self._send(200, json.dumps({"choices": [{"message": {"content": "ok"}}]}))

    def log_message(self, *args):
        pass


srv = ThreadingHTTPServer((host, port), H)
print("fake vllm: ready", flush=True)
srv.serve_forever()
