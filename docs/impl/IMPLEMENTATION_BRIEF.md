# Implementation brief: overnight build (deadline: tomorrow morning)

The owner approved building now. Baseline plan (winner, scored 9.21):
`docs/plans/fable/remote_tv_20261204_203730_v4.md`. Read only the sections your lane needs.

## Tonight's target (MVP, software complete, tested against a simulator)

By morning the owner must be able to: run the hub (on the Mac first, then the Pi 4), open
the phone web app in iPhone Safari, pair, and control the Samsung TV: power, volume, mute,
inputs, app grid + launch, text entry, D-pad/trackpad, media keys, plus voice and typed
natural-language commands (Tier 1 fast path + Tier 2 LLM). Physical tests on the real TV
happen in the morning; everything must therefore pass against `sim/` tonight.

Out of scope tonight: teach mode, ESP32, signed updates, roles beyond owner, backup,
beta. Do the simplest thing the plan allows; mark deferrals in your lane report.

## Ground rules (all lanes)

- Work ONLY in your lane's paths (table below). Shared contracts: `hub/remotetv/interfaces.py`
  (coordinator-owned; if you need a change, write it to `docs/impl/CONTRACT_CHANGES.md`
  and adapt locally with an adapter rather than editing others' code).
- Python 3.11-compatible code, asyncio, minimal deps. Venv: `hub/.venv` (aiohttp, pytest,
  pytest-asyncio installed). Add deps to `hub/requirements.txt` (append only).
- Tests in `hub/tests/test_<lane>_*.py`; run `cd hub && .venv/bin/pytest -q tests/test_<lane>_*.py`.
- No real network calls to TVs or clouds in tests. No secrets in the repo.
- Do not run git commit; the coordinator commits.
- Work fast and finish. When done, write `docs/impl/REPORT_<lane>.md` (what works, how to run,
  tests and results, deferrals, known risks) and reply with its path.

## Lanes

| Lane | Agent | Owns | Builds (plan sections) |
|---|---|---|---|
| `tv` | Claude Opus 5.5 | `hub/remotetv/tv/`, `sim/` | Samsung drivers implementing `TVDriver`: WSS 8002 remote with token store, REST 8001 apps, UPnP RenderingControl volume, WoL, text input (8.1, 6.2, 6.7, 6.9). Samsung TV **simulator** in `sim/` (fake WSS/REST/UPnP, token prompt, app list, key log) usable by every lane: `python -m sim --port-base 18000`. |
| `brain` | Claude Opus 5.5 | `hub/remotetv/core/`, `hub/remotetv/api/`, `hub/remotetv/__main__.py`, `hub/config.example.toml` | Hub process: hub API server (8.2) over HTTPS/WSS with pairing code + per-device token (9.1, simplified), coordinator with idempotency + statuses (4.6-4.8), router over channels (4.5), Tier 1 fast path (6.3), power-on/landing sequence (6.6), input (6.8), serves `web/` as static files at `/`. Uses `Planner` and `ExecutorClient` via interfaces (stub if not ready). `python -m remotetv --config config.toml`. |
| `exec` | Claude Opus 5.5 | `hub/remotetv_exec/`, `hub/remotetv/execclient/`, `deploy/pi/` | Executor daemon (8.4 framing, ops for CEC via `/dev/cec0`/`cec-ctl`, USB HID gadget via `/dev/hidg0`, IR via `ir-ctl` raw Samsung32) with a `--mock` backend for Mac; brain-side `ExecutorClient`; Pi 4 setup: configfs gadget script, systemd units, config.txt notes, `install.sh` (5.2-5.9, 10.1). |
| `ai` | Claude Opus 5.5 | `hub/remotetv/ai/` | `Planner`: tool schema (8.3), providers `openai_compat` (local server: vLLM/Ollama/LM Studio) and `anthropic` (default model `claude-haiku-5-5`), via plain aiohttp HTTP; risk policy (6.11); prompt hygiene (6.10); eval set (~60 cases) + offline harness with a mocked provider (13.3). |
| `web` | Claude Opus 5.5 | `web/` | Phone web app for iPhone Safari (no build step: plain HTML/CSS/JS): pairing screen, quick controls, D-pad + swipe pad, volume, inputs, app grid, keyboard-to-TV, hold-to-talk voice using `webkitSpeechRecognition` with partials, NL text box, outcome feed (3.2-3.4, 8.2). Add-to-Home-Screen manifest. |
| `ios` | Antigravity Gemini 4 Neon | `ios/` | Native SwiftUI app per section 7 against hub API 8.2 (Xcode project or Swift package). Xcode is not installed on this Mac, so it cannot be compiled tonight: write clean, complete code + README with build steps. |

## Integration contract highlights

- Hub API: follow plan 8.2 exactly for message names and fields. The `brain` lane publishes
  `docs/impl/HUB_API.md` (concrete JSON examples) within its first 30 minutes; `web` and `ios`
  build against it (start from plan 8.2 until it exists).
- Simulator ports: `tv` lane publishes `docs/impl/SIM.md` early (how to run, ports, token flow).
- Executor: `exec` publishes `docs/impl/EXECUTOR.md` early (ops, args, mock mode).
