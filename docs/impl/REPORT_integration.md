# Lane report: integration

Scope: make the six lanes work together end to end, and write the owner's morning runbook.
Brief: `docs/impl/INTEGRATION_BRIEF.md`. Nothing was committed.

**Result:** `cd hub && .venv/bin/pytest -q` gives **229 passed** (was 224) in about 39 s. The new
tests start the real processes (simulator, mock executor, hub with TLS) plus a fake OpenAI-compatible
LLM. They drive the hub API and the real web page in headless Chrome, and every check is made on
the simulated TV's own state. No real TV or cloud is contacted.

## What the brief required, and where it stands

| # | Requirement | State | Where |
|---|---|---|---|
| 1 | One-command local demo; real components loaded and logged | Done | `scripts/dev_up.sh` (also `scripts/tv_up.sh` for the real TV) |
| 2 | Automated e2e test: pairing, power, volume, mute, input, apps, D-pad, text, Tier 1 and Tier 2 NL, checked on the simulator | Done, 4 tests | `hub/tests/test_e2e_system.py`, harness `hub/tests/_e2e_stack.py` |
| 3 | Web app against the live hub, headless browser | Done, 13 UI steps, no console errors | `hub/tests/test_e2e_web.py` + `web/dev/e2e_real_hub.mjs` |
| 4 | iOS API usage vs the real server | Checked against a running hub; 6 fixes, 6 open items | `ios/` (see below) |
| 5 | `config.example.toml`: real TV, cloud AI, local AI, executor on/off | Done | `hub/config.example.toml` |
| 6 | Pi 4 path coherent with how the hub starts | 4 bugs fixed | `deploy/pi/` |
| 7 | Runbook (A Mac + TV, B Pi, C AI, D top 8 failures) | Done | `docs/impl/RUNBOOK.md` |

## Integration bugs found and fixed

These would each have broken the morning test. Every fix is covered by a test or by a run.

1. **Tier 2 was silently off with the example config.** `[ai] provider/model/api_key_env` were flat
   keys, but `build_planner` only reads `[[ai.providers]]`, so the hub started with no providers.
   Fixed two ways: the example now uses `[[ai.providers]]`, and `build_planner` also accepts the
   flat shorthand (`remotetv/ai/config.py` `shorthand_providers`). `caps.tier2` is now false when
   there are no providers.
2. **`[tv] port_base` and `client_name` were ignored.** `make_driver` dropped unknown keys, so a
   simulator config pointed at ports 8001/8002 and the client name never applied. `make_driver`
   now expands `port_base` to the simulator's ports and MACs, and maps `client_name` to `name`
   (`remotetv/tv/__init__.py`).
3. **With an executor, CEC and USB actions never reached the simulator.** The mock executor keeps
   its own pretend TV. "Power off" went over CEC to that TV while the simulator stayed on, and
   USB typing vanished. Added `--mock-sim URL`
   (`remotetv_exec/backends/simbridge.py`) so it reads the simulator's power before each action,
   applies CEC/IR power changes to it, and decodes USB keyboard reports into keys and characters
   (new sim endpoint `POST /_sim/usb`; keys logged with channel `usb`). Dev only: the Linux backend
   is untouched.
4. **TV pairing happened only once, at hub start.** If the TV was off then, or the Allow prompt
   was refused or missed, the hub never paired until restarted (the driver never prompts outside
   `connect()`). Now:
   - while there is no token, the hub retries every 10 s, so the prompt appears when the TV comes
     on;
   - a refusal prints how to retry;
   - you can ask again with `tv` on the console or `SIGUSR2` under systemd
     (`core/hub.py` `_warm`, `pair_tv`; `[tv] pair_retry_s`).
   Both cases have e2e tests.
5. **Pi: the web app was not served.** `web_root = "../web"` was resolved relative to
   `/data/config/` → `/data/web`, which doesn't exist. `install.sh` now writes `web_root`,
   `data_dir` and `[executor] client` into the Pi config. `__main__` also falls back to `<repo>/web`
   when the configured `web_root` is missing.
6. **Pi: the brain could not write its data dir.** `/data` stayed root-owned, but the hub writes
   `identity.json` and `tls/` there. `install.sh` now chowns `$DATA` itself.
7. **Pi: the brain probed the executor once at boot**, so it could run network-only forever if
   systemd started it before the executor opened its socket. `adapters.load_executor` now waits up
   to 15 s (`[executor] connect_wait_s`).
8. **Pi: no place for the cloud API key.** Added the root-only `/etc/default/rtv-secrets`
   (created mode 600 by `install.sh`, read by `rtv-brain.service`). `rsync` no longer copies a
   Mac's `hub/data/` or `hub/config.toml` to the Pi.

**Component report.** At start the hub prints and logs which real components it loaded, for
example:

```
TV driver : REAL  SamsungTVDriver -> 127.0.0.1 (REST :18001, WSS :18002, UPnP :18197; token …/secrets/tv_tokens.json)
Executor  : REAL  SocketExecutorClient …/.dev/exec.sock caps=cec,consumer,hdmi_out,ir_rx,ir_tx,kbd,mouse,usb_rebind
AI planner: REAL  LLMPlanner policy=cloud_first providers: offline(ScriptedProvider)
```

Stand-ins are labelled `STAND-IN` or `OFF`. The e2e tests check these lines.

## How to run

```bash
scripts/dev_up.sh            # sim + mock executor (bridged) + hub with TLS on :8443, --pair; prints URL + code
scripts/dev_up.sh --no-exec  # network-only (like the Mac + real TV setup); --fresh forgets pairings
RTV_AI=anthropic|openai|offline|none scripts/dev_up.sh   # default: anthropic if ANTHROPIC_API_KEY is set, else offline
scripts/tv_up.sh 192.168.1.50                            # real TV over Wi-Fi (Runbook A)
cd hub && .venv/bin/pytest -q tests/test_e2e_*.py         # 5 e2e tests, about 15 s
```

`dev_up.sh` was run by hand: it reports REAL components, and a scripted phone over its HTTPS/WSS
moved the simulator for every feature. `tv_up.sh` was run against an unreachable IP: it warns,
then the hub still serves and pairs phones.

## What the e2e tests cover

`test_full_system`, run twice (`wifi-only` and `with-executor`):

- **Setup:** component lines; `/v1/health`.
- **Pairing:** bad code gets 401, good code works once, then the window is closed.
- **Session:** WSS welcome caps (tier2, absolute volume, inputs, text methods per executor).
- **D-pad and keys:** up, down, left, right, OK, back, home, in order on the simulator.
- **Volume:** `set_volume` verified by UPnP readback; `adjust_volume`; the volume key.
- **Mute:** set on and off (verified), then the toggle key.
- **Input:** HDMI2.
- **Apps:** `list_apps`; `launch_app` YouTube (verified foreground).
- **Text:** revision 1, then revision 2 with submit; the simulator receives "star wars". In
  executor mode the characters arrive over USB.
- **Tier 1:** "volume 15" and "open netflix" are verified, and the model is not called.
- **Tier 2:** a free-form sentence goes to the fake LLM, which returns `launch_app` and
  `set_volume`; the simulator ends on Prime Video at volume 25. A text-only model answer fails
  closed and changes nothing.
- **One-shot HTTPS:** `/v1/state`, `/v1/command` (verified), `/v1/apps`.
- **Power:** off (CEC with the executor, KEY_POWER without), then on (WoL, plus CEC with the
  executor), verified. Keys work again afterwards, with no second Allow prompt.

`test_tv_off_at_hub_start_pairs_once_it_is_on` and `test_tv_refuses_pairing_hub_says_how_to_retry`
cover bug 4.

`test_web_app_against_real_hub` drives headless Chrome at iPhone size against the hub-served
page. It pairs from the `#pair=` link, then checks:

- the header state;
- the volume key and the slider;
- the mute button (both ways);
- the D-pad;
- the apps grid (the TV's real list) and launching Netflix;
- the input buttons from caps (Xbox → HDMI2);
- typed Tier 1 (Done, with Undo offered) and typed Tier 2;
- the keyboard sheet, with live text in the TV field and submit;
- power off and on;
- that a reload stays paired.

It finishes with no console errors. The test skips if node or Chrome is missing.

## Web app vs the server

No protocol mismatches were found. Every message and endpoint the page uses was exercised against
the real server in the browser test above. The `nl.ask` difference flagged in REPORT_web.md is
not a problem: the server accepts both the web app's new `nl.request` and the iOS app's
`nl.answer`. One cosmetic issue: a Tier 1 outcome reads "volume 12 → volume 12", because the hub's
`text` repeats the command.

## iOS vs the server

Audited against a running hub: 50 captured WS frames and 12 HTTP bodies, plus the Kit's own
transport classes compiled on macOS and run against the live hub (18 checks).
`swift run RemoteTVKitVerifier` gives 9/9 PASS, including a new test that decodes every captured
real frame. Edited app/extension files pass `swiftc -parse`. The app itself cannot be built
without Xcode.

Fixed in `ios/`:

1. **Certificate pinning rejected the real hub.** iOS compared base64url pins, but the hub
   publishes hex (`/v1/health`, QR `c=`, console). Pins now compare as hex; other encodings are
   still accepted.
2. The QR parser rejected the empty `c=` of a `--no-tls` hub. It now means a plain connection
   with no pin.
3. The `mute_on` quick action is not accepted by `POST /v1/quick` (400). Removed from the app and
   the widget.
4. `audio_output` values `cec_audio` and `audio_system` were decoded as unknown. Both now map to
   the soundbar mode.
5. Cancelling or dismissing an `nl.ask` sent "Cancel" back as an answer, which the server would
   re-plan. It now sends `nl.cancel`.
6. The pairing secret field forced uppercase, but the secret is case-sensitive. It now
   capitalizes only for the 8-character code.

Open (reported, not fixed):

- No Bonjour advertisement, so "Hubs Found" spins forever. Use manual IP + code.
- Hostnames outside the allowlist get 421. Use the IP.
- On `E_AUTH` the app stops but doesn't route to re-pairing.
- `red/green/yellow/blue` keys are defined but unknown to the server. No view uses them.
- Locale is sent as `en_US`; the server ignores locale.
- A possible race in the activity feed for very fast key results (`RemoteStore.swift:565`).

## Other checks

- **Anthropic request shape for `claude-haiku-5-5`** (no live call made), checked against the
  current API reference. All of these are accepted on Haiku 5.5:
  - `anthropic-version: 2026-10-21`;
  - `thinking: {type: disabled}` (allowed at effort `high` or below, and we send `low`);
  - `tool_choice: {type: any}`;
  - `output_config.effort: low`;
  - no sampling params;
  - top-level `strict` with `required` + `additionalProperties: false`;
  - `cache_control` on the system block.
- **Python 3.11:** every `.py` in the repo parses with `ast.parse(feature_version=(3, 11))`.
  The venv is 3.15; there is no 3.11 interpreter on this Mac.

## Not verified (needs the real hardware in the morning)

- The real Samsung TV: everything in plan 8.1 is still [U] until the owner's set answers. The
  simulator mirrors community-documented shapes.
- iPhone Safari: the self-signed certificate warning, WSS, and voice (`webkitSpeechRecognition`)
  over HTTPS.
- Wake-on-LAN from a Mac on Wi-Fi to the TV.
- The Pi: `install.sh` was syntax-checked and its config rewrite was run against the example, but
  nothing has run on a Pi (gadget, CEC, IR, systemd sandbox).
- A real Anthropic or local-model call.

## Files

- **New:**
  - `scripts/dev_up.sh`, `scripts/tv_up.sh`
  - `hub/remotetv_exec/backends/simbridge.py`
  - `hub/tests/_e2e_stack.py`, `hub/tests/test_e2e_system.py`, `hub/tests/test_e2e_web.py`
  - `web/dev/e2e_real_hub.mjs`
  - `docs/impl/RUNBOOK.md`, this report
- **Changed:**
  - `hub/config.example.toml`
  - `hub/remotetv/__main__.py`
  - `hub/remotetv/core/hub.py`, `hub/remotetv/core/adapters.py`
  - `hub/remotetv/tv/__init__.py`
  - `hub/remotetv/ai/config.py`
  - `hub/remotetv_exec/__main__.py`
  - `sim/server.py`
  - `deploy/pi/install.sh`, `deploy/pi/README.md`, `deploy/pi/systemd/rtv-brain.service`
  - `.gitignore` (adds `.dev/` and `hub/config.toml`)
  - 7 files under `ios/` (listed in `git status`)
- `docs/plans/COORDINATOR_HANDOFF.md` also shows changes, but they are not mine.
