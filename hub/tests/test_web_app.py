"""Web lane tests: static checks on web/, node unit tests, and HubClient against the mock hub."""
from __future__ import annotations

import json
import pathlib
import re
import shutil
import socket
import subprocess
import sys
import time
import urllib.request

import pytest

ROOT = pathlib.Path(__file__).resolve().parents[2]
WEB = ROOT / "web"
NODE = shutil.which("node")
needs_node = pytest.mark.skipif(NODE is None, reason="node not installed")


def test_index_references_existing_files():
    html = (WEB / "index.html").read_text()
    refs = [r for r in re.findall(r'(?:href|src)="([^"#:]+)"', html) if not r.startswith("/v1/")]
    assert refs, "no references found"
    for ref in refs:
        assert (WEB / ref).is_file(), f"index.html references missing {ref}"


def test_manifest_is_valid_and_icons_exist():
    m = json.loads((WEB / "manifest.webmanifest").read_text())
    assert m["display"] == "standalone" and m["start_url"]
    for icon in m["icons"]:
        assert (WEB / icon["src"]).is_file(), icon["src"]
    png = (WEB / "icons/apple-touch-icon.png").read_bytes()
    assert png[:8] == b"\x89PNG\r\n\x1a\n"


def test_every_dom_id_used_by_app_exists():
    html = (WEB / "index.html").read_text()
    ids = set(re.findall(r'\bid="([^"]+)"', html))
    js = (WEB / "js/app.js").read_text()
    used = set(re.findall(r'\$\("#([A-Za-z0-9_-]+)', js))
    missing = used - ids
    assert not missing, f"app.js uses ids not in index.html: {sorted(missing)}"


def test_data_keys_are_known_logical_keys():
    html = (WEB / "index.html").read_text()
    proto = (WEB / "js/proto.js").read_text()
    known = set(re.findall(r'"([a-z_0-9]+)"', proto.split("export const KEYS = [")[1].split("];")[0]))
    for k in set(re.findall(r'data-key="([^"]+)"', html)):
        assert k in known, f"data-key {k} not in KEYS"


def test_no_external_network_dependencies():
    for p in list(WEB.glob("*.html")) + list(WEB.glob("js/*.js")) + list(WEB.glob("css/*.css")):
        text = p.read_text()
        assert not re.search(r'(?:src|href)="https?://', text), f"{p.name} loads a remote resource"
        assert "http://" not in text.replace("http://www.w3.org", ""), f"{p.name} contains http:// URL"


@needs_node
@pytest.mark.parametrize("name", ["proto.js", "hub.js", "voice.js", "app.js"])
def test_js_parses(name):
    r = subprocess.run([NODE, "--check", str(WEB / "js" / name)], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr


@needs_node
def test_node_unit_tests():
    r = subprocess.run([NODE, "--test", str(WEB / "tests/proto.test.mjs")], capture_output=True, text=True, cwd=WEB)
    assert r.returncode == 0, r.stdout + r.stderr


def _free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@pytest.fixture()
def mock_hub():
    port = _free_port()
    secret = "TEST-PAIR-1"
    proc = subprocess.Popen([sys.executable, str(WEB / "dev/mockhub.py"), "--host", "127.0.0.1", "--port", str(port),
                             "--secret", secret, "--latency-ms", "5"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    url = f"http://127.0.0.1:{port}"
    deadline = time.time() + 10
    while time.time() < deadline:
        try:
            urllib.request.urlopen(url + "/v1/health", timeout=0.5)
            break
        except Exception:
            time.sleep(0.1)
    else:
        proc.kill()
        pytest.fail("mock hub did not start: " + proc.stdout.read().decode())
    yield url, secret
    proc.terminate()
    proc.wait(timeout=5)


def test_mock_hub_serves_the_app(mock_hub):
    url, _ = mock_hub
    body = urllib.request.urlopen(url + "/").read().decode()
    assert "<title>Remote TV</title>" in body
    js = urllib.request.urlopen(url + "/js/app.js")
    assert "javascript" in js.headers.get("Content-Type", "")


@needs_node
def test_hub_client_against_mock_hub(mock_hub):
    url, secret = mock_hub
    r = subprocess.run([NODE, "--test", str(WEB / "tests/hub.integration.test.mjs")], capture_output=True, text=True,
                       cwd=WEB, env={"PATH": "/usr/bin:/bin:" + str(pathlib.Path(NODE).parent),
                                     "MOCK_HUB_URL": url, "MOCK_SECRET": secret}, timeout=60)
    assert r.returncode == 0, r.stdout[-4000:] + r.stderr[-2000:]
    assert "# skipped 0" in r.stdout or "skipped 0" in r.stdout
