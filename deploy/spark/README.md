# DGX Spark: Inkling-2-Mini on demand

The Spark stays on. The model (Inkling-2-Mini under vLLM, about 20 GB of the Spark's unified
memory) loads when someone opens the remote and unloads after it has been idle, so the memory is
free the rest of the time. `rtv-ai-manager` does this; the hub (and the phone) only talk to it.

```
phone opens the remote -> hub: POST /wake ------> rtv-ai-manager (Spark, 100.x.y.z:8090)
                          hub: POST /wake every 300 s while a remote is in use (keepalive)
                                                    | starts scripts/serve_inkling.sh
                                                    v
Tier 2 request -------> vLLM (Spark, 100.x.y.z:8000/v1, model "inkling-2-mini")
```

Both ports are bound to the Spark's **Tailscale IP only**, not the LAN.

## Install

```bash
# on the Spark, from a checkout of this repo (or a copy of deploy/spark + scripts/serve_inkling.sh)
sudo deploy/spark/install.sh --add-docker-group /path/to/Inkling-2-Mini
docker pull vllm/vllm-openai:nightly        # optional: fetch the ~12 GB image now, not on first use
```

Options: `--idle-min N` (unload after N minutes without use, default 30), `--mask-sleep` (stop the
Spark from ever suspending; the installer tells you whether that is needed), `--uninstall`.
Running it again is safe; it restarts the service (which unloads the model if it was loaded).

What it writes:

| Path | What |
|---|---|
| `/opt/rtv-ai/` | `rtv-ai-manager.py`, `serve_inkling.sh`, this README |
| `/etc/default/rtv-ai` | `RTV_GPU_UTIL` (memory share, default 0.40), `RTV_MAX_LEN`, `RTV_IMAGE`, `RTV_EXTRA_ARGS`; kept on reinstall |
| `/etc/systemd/system/rtv-ai-manager.service` | runs as you (`User=`), `Restart=always`, after Tailscale and docker |

The service runs as the user who ran `sudo`, who must be in the `docker` group
(`--add-docker-group` does that). The model folder must be readable by that user.

## Hub side

In the hub's `config.toml`:

```toml
[ai.wake]
url = "http://100.x.y.z:8090"     # the Spark's Tailscale IP
# active_window_s = 1800           # keepalives stop 30 min after the last command

[[ai.providers]]                   # put the Spark first
name = "dgx-spark"
kind = "openai_compat"
base_url = "http://100.x.y.z:8000/v1"
model = "inkling-2-mini"
timeout_s = 7                      # measured: p90 3.8 s, max 6.3 s per Tier 2 turn
```

## API

| Call | Returns |
|---|---|
| `POST /wake` (empty body) | `{"state": "off\|starting\|ready\|failed", "since": <unix s>, "detail": "..."}`. Starts the model if needed and resets the idle timer. Idempotent. |
| `GET /status` | The same JSON, no side effects. |

- `starting` lasts about 2.5 min (measured: 136 s once vLLM's compile cache is filled, 280 s for the
  very first load after an install or an image update, plus the image download the first time).
- `failed`: `detail` has the last lines of the server's output. A `/wake` within 30 s of a
  failure doesn't restart it (no restart loop); after that it tries again.
- Activity that keeps the model loaded: `/wake` calls and requests vLLM reports in `/metrics`.
- If a model server is already running when the manager starts, it adopts it when the
  `rtv-inkling` container is running (and may unload it later); any other server on port 8000 is
  treated as external and never stopped.

## Checks

```bash
systemctl status rtv-ai-manager
journalctl -u rtv-ai-manager -f                 # state changes, wakes, and vLLM's own output
curl -s http://100.x.y.z:8090/status            # from the Mac: {"state": "off", ...}
curl -s -X POST http://100.x.y.z:8090/wake      # load it now; poll /status until "ready"
curl -s http://100.x.y.z:8000/v1/models         # vLLM itself, once ready
docker ps --filter name=rtv-inkling             # the running model container
```

Unloading: SIGTERM to the server's process group, then `docker stop rtv-inkling`, then SIGKILL,
each with a timeout. `systemctl stop rtv-ai-manager` unloads the model too.

## Troubleshooting

| Symptom | Look at |
|---|---|
| `failed` with "out of memory" / "Free memory on device" | lower `RTV_GPU_UTIL` in `/etc/default/rtv-ai` (or `RTV_MAX_LEN`), restart the service |
| `failed` with "not ready after 900 s" | the first image download is slow: `docker pull` it by hand, then `/wake` again |
| `/status` doesn't answer from the Mac | `tailscale ping` the Spark; `systemctl status rtv-ai-manager`; ufw (the installer prints the rule) |
| "permission denied ... docker.sock" in the journal | the user isn't in the `docker` group: rerun the installer with `--add-docker-group` |

## Development

`hub/tests/test_spark_ai_manager.py` runs the manager against a fake model server
(`hub/tests/_fake_vllm.py`) and a fake docker CLI (`hub/tests/_fake_docker.py`); no GPU needed.
