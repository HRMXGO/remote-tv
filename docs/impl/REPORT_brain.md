# Lane report: `brain` (hub process)

Owner paths: `hub/remotetv/core/`, `hub/remotetv/api/`, `hub/remotetv/__main__.py`,
`hub/config.example.toml`, tests `hub/tests/test_brain_*.py` (+ helper `hub/tests/_brain_util.py`).
Published contract: `docs/impl/HUB_API.md`. Integration notes: the `brain` section of
`docs/impl/CONTRACT_CHANGES.md`. No new dependencies (aiohttp only; `openssl` CLI for the cert).

## What works (tested against the simulator and mocks)

| Area | Plan | State |
|---|---|---|
| Hub API over HTTPS + WSS: `session.hello/welcome`, `ping/pong`, `state.update` (≤ 4/s, plus a 5 s poll while a phone is connected), `cmd.key`, `cmd.tool`, `cmd.text`, `cmd.pointer`, `kbd.*`, `nl.request/final/cancel/answer`, `nl.route/plan/progress/confirm/ask/result`, errors with the 8.2 codes | 8.2 | Done |
| One-shot `GET /v1/health`, `GET /v1/state` (full/quick), `POST /v1/command` (5 s), `POST /v1/quick` (2 s), `POST /v1/pair`, plus `GET /v1/apps`, `GET /v1/cert.pem` | 8.2 | Done |
| Pairing: 5-minute single-use window; 128-bit secret (link `#pair=` / `rtv://` QR text) **or** 8-char code; per-device full + quick credentials (256 bits), SHA-256 hashes only on disk (`data/secrets/devices.json`, 0600); pair rate limit 5/min + 10-min lockout; auth-failure limit | 9.1 (simplified) | Done; every phone is an owner |
| `Host` allowlist (421), cross-origin refusal (403), no cookies, no CORS, per-hub self-signed TLS cert generated at first start | 9.3 | Done, with the same-origin deviation below |
| Coordinator: request-ID replay (60 s, also for in-flight duplicates), TTL with `sent_hub_ms` (E_EXPIRED at dequeue), one serial key lane, Tier 0 pre-emption of a running sequence, NL admission (one runs, one waits, third gets `E_BUSY`), prompts with 30 s timeout, cancel during planning | 4.6–4.8 | Done |
| Press-and-hold: credits (2 per refresh, expire after 300 ms), stall stop, 5 s cap, 15-step cap for volume up, `up` stops at once | 4.8 | Done |
| Router: per-key channel choice (Samsung WS → USB HID → IR), health demotion, relative actions sent once, fallback only on provable non-delivery, ambiguous results stop a sequence | 4.5, 4.6, 6.12 | Done |
| Volume: UPnP setter + readback (`verified`), read-then-step fallback, `unsupported` + offer to step when the audio output isn't the TV speakers; loudness guard (> 60, or a rise of more than 30) for spoken/typed requests | 4.5, 6.7 | Done |
| Mute: setter with readback, else toggle key reported as "toggled" | 4.5 | Done |
| Apps: catalog = TV list + config + aliases; fuzzy entity resolver; launch verified by the driver | 4.5 | Done |
| Inputs: per-input `mechanism` = `key` (`KEY_HDMIn`) or `source_list` (opens the list and says so); always `sent_unverified` | 6.8 | Done (mechanism is chosen in config until Phase 0 proves one) |
| Power on: evidence first; WoL burst (driver + executor `wol.tx` if present); IR discrete ON only if `proven`; CEC wake now / held per `cec_ivo_input_effect`; confirmation before a held CEC wake; verification (strong evidence / unreachable→answering / WS session answers); readiness wait (WS + `ui_ready_ms`); landing (leave/home/last_app/app:id; Home forced after CEC) | 6.6 | Done (arm B and C paths) |
| Power off: CEC Standby to address 0 → IR discrete OFF → network power key **only** with strong "on" evidence, else asks | 6.6 | Done |
| Text: `kbd.state` contract; `network_text` (whole string each revision, submit); `hid_typing` (longest-common-prefix diff, Backspaces, US layout table, 64-key `hid.seq` batches, partial-delivery accounting "typed n of m"); stale revisions `cancelled/superseded`; `secret` text never logged | 6.9 | Done |
| Tier 1 matcher (pure function; ~40 intents: power, volume step/set/amount, mute, inputs, apps, search, nav with counts, OK/home/back, playback, channels, type, again/undo, state questions; declines conjunctions/negations/unknowns) | 6.3 | Done; 43 conformance vectors |
| Context (120 s): "again", "undo" (inverse for volume set/step and mute), `undo` offered in `nl.result` | 6.3 | Done |
| Tier 2: `Planner` from the ai lane with an 8 s deadline, cancellable; brain-side validator over the whole plan (closed tool set, args, app existence, loudness, 6.11 rule 2 "no OK unless asked", rule 3 "unknown state ⇒ confirm key sequences"); ai-lane confirmations shown as `nl.confirm`; `PlanningError` mapped to its status | 4.3, 6.3, 6.11 | Done |
| Serves `web/` at `/` | brief | Done (web lane's app already speaks HUB_API.md) |

## How to run

```bash
cd hub
cp config.example.toml config.toml          # edit [tv] host + MACs, [ai] keys via env var
.venv/bin/python -m remotetv --config config.toml
```

- The console prints `https://<mac-ip>:8443/`, and, while no phone is paired (or with `--pair`,
  or after typing `pair` + Enter, or on `SIGUSR1`), the pairing code, link and QR text.
- On the iPhone: open the link in Safari, accept the self-signed certificate warning (or first
  install `https://<ip>:8443/v1/cert.pem` as a profile and trust it under *Settings → General →
  About → Certificate Trust Settings*), and the page pairs from `#pair=`. Then press **Allow** on
  the TV (the hub connects to the TV at start; the token is kept in `data/secrets/tv_tokens.json`).
- No TV: add `--fake-tv`. Plain HTTP for desktop development: `--no-tls`.
- Against the simulator: `hub/.venv/bin/python -m sim --port-base 18000` and use the `[tv]` block
  from `docs/impl/SIM.md` (`host=127.0.0.1`, `rest_port=18001`, `ws_port=18002`,
  `upnp_port=18197`, `wol_host=127.0.0.1`, `wol_port=18009`, `mac_wireless=02:00:5E:10:00:01`).
- With the executor (Pi full hub, or the Mac mock): `[executor] client = "auto"`,
  `socket = "/run/rtv/executor.sock"` (Pi) or the mock's socket
  (`python -m remotetv_exec --mock --socket /tmp/rtv-executor.sock`).
- Tier 2: `[ai] planner = "auto"` uses `remotetv.ai.build_planner(cfg.ai)`; with no provider key
  it fails closed ("No AI provider is configured for this mode"); Tier 1 still works.
- Pi 4: `deploy/pi/systemd/rtv-brain.service` already runs
  `python -m remotetv --config /data/config/config.toml` (exec lane); set `data_dir = "/data"`-style
  paths and `[executor] client = "auto"` there.

## Tests and results

```
cd hub && .venv/bin/pytest -q tests/test_brain_*.py      # 83 passed in 8.8 s (3 runs, no flakes)
cd hub && .venv/bin/pytest -q tests                       # whole repo: 224 passed
```

- `test_brain_tier1.py` (43): Tier 1 vectors and declines.
- `test_brain_core.py` (28): replay, TTL, holds (credits, stalled link, `up`), HID fallback only
  on provable failure, ambiguous never resent, volume verify / read-then-step / soundbar
  unsupported, mute, launch, inputs, power on via WoL + landing, honest power-on failure, power-off
  toggle gating + confirm, CEC via executor, network text revisions, HID diff typing, NL Tier 1 +
  undo/again, loudness guard, Tier 2 + validation + OK rule, no-planner fail-closed, PlanningError,
  pre-emption, `E_BUSY`, cancel during planning, partial → final, AI confirmation, one-shot +
  quick, state broadcast.
- `test_brain_api.py` (8): health, pairing by secret and by code, single use, hashed storage,
  rate limit, full vs quick credential, `Host` 421 (incl. IPv6 zone id), `Origin` 403 / same-origin
  OK, WS hello-before-anything, header bearer, protocol version, static files + traversal.
- `test_brain_sim.py` (4): hub → real `SamsungTVDriver` → `sim/`: keys, volume 25 verified, mute
  verified, YouTube/Netflix launch verified, HDMI2, text submit, power off then WoL power on with
  Home landing, state readback.
- Manual smoke (process level, TLS): `python -m sim` + `python -m remotetv` + curl pairing by code +
  a WSS client: key, set_volume (verified), "open netflix" (verified), "mute" (verified),
  Tier 2 without a key (failed closed), "turn off the tv", "turn on the tv" (verified, went Home).
  Same with `remotetv_exec --mock`: `hid_typing` chosen, "Hello" typed through `hid.seq`, power off
  sent as CEC claim + Standby to address 0.

## Deviations from the plan (all deliberate, for tonight)

- **Same-origin requests are allowed.** Plan 9.3 refuses any `Origin`; the hub now serves the web
  app itself, so `Origin == https://<Host>` is accepted and every other origin gets 403.
- **WS credential in `session.hello`.** Browsers cannot set `Authorization` on an upgrade. The
  header still works (iOS); the hello credential is accepted only as the first frame (5 s).
- **8-char pairing code** alongside the 128-bit secret (typing a 22-char secret on a phone is
  hostile). 40 bits, single use, 5-minute window, 5 attempts/min then a 10-minute lockout.
- **All paired phones are owners.** Members, invites, promote/demote, revoke are deferred.

## Deferred (not built tonight)

- Bonjour `_remotetv._tcp` advertisement (no zeroconf dependency); phones use the typed/linked IP.
- Roles beyond owner, `pair.*` / `config.*` / `profile.*` / `diag.*` / `path.*` management
  messages, revocation, hub-button flows, pairing QR on the TV via `hdmi.show` (console only).
- Early commit (OD-23, off by default anyway) and ducking; `nl.early` is never sent.
- Teach mode, paths, recipes, macros: `navigate_menu` / `run_macro` return `unsupported`;
  `search_app` launches the app and pushes `kbd.state` (`trigger: "flow"`, `prefill: <query>`)
  so the phone opens the keyboard.
- Text-method learning per app, the 12-app foreground probe, IME-event-driven "TV keyboard is
  open" pill (the driver exposes `add_listener`; the brain does not subscribe yet), `kbd.set_method`
  with `remember`.
- Passive CEC input/power evidence, SmartThings, Frame/Art Mode, trace store and diagnostics,
  per-device key-injection rate limits, provider fallback order (the ai lane owns policy).
- Hub clock: `sent_hub_ms` is honoured, but the app's estimate is only as good as its ping math.

## Known risks for the morning

1. **Safari + self-signed TLS.** The page loads after tapping through the warning; WSS and
   `webkitSpeechRecognition` (secure context) should then work but are unverified on this iOS.
   If WSS fails, install and trust `/v1/cert.pem` (cert is 825 days, SANs = hub IPs,
   `<hub-id>.local`, `localhost`). A new IP after DHCP changes means a cert mismatch: delete
   `data/tls/` to regenerate (and re-pair if the app pinned the hash).
2. **Power evidence on the real TV.** With `evidence_strong = []` the driver reports "on" as weak;
   the brain upgrades it when the remote WebSocket reconnects with the stored token. If the TV's WS
   keeps answering after power-off, "turn off" could be judged wrongly as "on": watch it in S1/S8.
   Power off without an executor uses the toggle key only after that check, otherwise it asks.
3. **Inputs.** `KEY_HDMIn` is reported dead on some sets (6.8). If it does nothing, set that
   input's `mechanism = "source_list"`.
4. **Play/Pause** alternates `KEY_PLAY`/`KEY_PAUSE` from the hub's own memory (the TV doesn't
   tell us); the first press sends Pause. `play_pause_mode = "play_key"` makes it always Play.
5. **The TV's Allow prompt** appears when the hub starts (it connects at once). Be in front of the
   TV for the first run; afterwards the token in `data/secrets/tv_tokens.json` avoids prompts if
   Access Notification is "First time only".
6. **App IDs** are community-reported [U]; the driver's list replaces them when the TV reports one.
