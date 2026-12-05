# Lane report: `tv` (Samsung drivers + simulator)

Paths: `hub/remotetv/tv/`, `sim/`, tests `hub/tests/test_tv_*.py` and helper `hub/tests/_tv_sim.py`.
Docs: `docs/impl/SIM.md` (simulator), a note to `brain` in `docs/impl/CONTRACT_CHANGES.md`.
Deps: none added (aiohttp only; the simulator also needs the `openssl` binary to make its test cert).

## What works (all against `sim/`)

| Area | Plan | Status |
|---|---|---|
| WSS :8002 remote, base64 client name, token query param | 8.1 | Done |
| Connection manager: `idle → connecting → awaiting_allow → connected → degraded → unreachable`, `denied`, `unauthorized`, `cert_mismatch` | 6.2 | Done. `awaiting_allow` is emitted when no connect event arrives within 1.5 s |
| Token store (JSON, atomic write, mode 0600, keyed by `tv_id`), token bound to a fixed client name | 6.2, 9.4 | Done |
| Certificate pin on first pairing; `pin_policy = "warn"` (default: flag + still connect) or `"enforce"` | 6.2, 9.5 | Done (aiohttp `Fingerprint`) |
| Keepalive ping 30 s, reconnect backoff 0.5/1/2/5 s, then a REST poll every 10 s while the TV sleeps; never auto-reconnects without a token | 6.2 | Done |
| Keys `Click`/`Press`/`Release`, key pacer (`key_interval_ms`, default 150) | 8.1, 6.2 | Done. Sent once; `FAILED` only if provably undelivered |
| Pointer `ProcessMouseDevice` Move | 8.1 | Done (not paced) |
| Apps: REST `POST /api/v2/applications/<id>` with readback via app status → `verified`; WS `ed.apps.launch` fallback; 404 → `failed` "not installed" | 4.5, 8.1 | Done |
| App list: WS `ed.installedApp.get`, else a parallel REST probe of a candidate catalog (`tv/catalog.py`, 15 apps) | 8.1, 6.9 | Done |
| Text (`network_text`): `custom.remote.textReceived` once per session, `SendInputString` (whole string), `SendInputEnd` or Enter per profile; IME events tracked (`ime_open`) | 6.9, 8.1 | Done. Text is redacted in `StepResult.tool.args` |
| UPnP RenderingControl: description discovery at `:9197/dmr`, Get/SetVolume, Get/SetMute, readback → `verified` | 4.5, 6.7 | Done. `audio_output != "tv_speakers"` → absolute volume `unsupported` |
| Mute: setter with readback, else `KEY_MUTE` reported `"toggled"` | 4.5 | Done |
| WoL: 3 rounds × every known MAC, 100 ms apart, UDP broadcast :9; MAC learned from REST `wifiMac` if not configured | 6.6, 5.8 | Done |
| Power evidence (4.4): REST unreachable → `standby`/weak; REST answering → `on`/weak; unreachable→answering within 120 s of a WoL → `on`/**strong**; REST power field / WS session become strong only when listed in `evidence_strong` (after S8) | 4.4 | Done |
| Simulator: WSS (self-signed TLS) + legacy ws, token prompt (auto/manual/deny/timeout), REST, UPnP, WoL UDP, listeners closed in standby, REST linger, ignored-key fault injection, key latency, IME events, control API + event log | 13.1 #3 | Done |
| Manual CLI for the physical tests: `python -m remotetv.tv` | S1 | Done |

## How to run

```bash
# simulator (other lanes use this too)
hub/.venv/bin/python -m sim --port-base 18000 -v

# driver CLI, against the sim or the real TV
cd hub
.venv/bin/python -m remotetv.tv --sim 18000 pair
.venv/bin/python -m remotetv.tv --host <TV_IP> info          # REST device info (model, wifiMac, PowerState)
.venv/bin/python -m remotetv.tv --host <TV_IP> pair          # press Allow on the TV; token -> ~/.remotetv/tv_tokens.json
.venv/bin/python -m remotetv.tv --host <TV_IP> key KEY_VOLUP KEY_MUTE
.venv/bin/python -m remotetv.tv --host <TV_IP> keytest       # S1 step 4: each key, you answer seen y/n
.venv/bin/python -m remotetv.tv --host <TV_IP> apps | launch 111299001912 | volume 20 | mute on | state
.venv/bin/python -m remotetv.tv --host <TV_IP> text "hello" --submit   # open a search field first
.venv/bin/python -m remotetv.tv --host <TV_IP> watch         # print TV events (IME, etc.)
.venv/bin/python -m remotetv.tv --host <TV_IP> --mac <TV_MAC> wol      # after turning the TV off
```

In the hub (brain lane): `from remotetv.tv import make_driver; drv = make_driver(cfg.tv)`.
`[tv]` keys map 1:1 onto `SamsungConfig` (`hub/remotetv/tv/config.py`); the useful ones:

```toml
[tv]
host = "192.168.1.50"          # DHCP reservation recommended
mac_wired = ""                 # both MACs: a wrong MAC is the commonest WoL failure
mac_wireless = ""
token_file = "~/.remotetv/tv_tokens.json"
wol_host = "255.255.255.255"   # or the subnet broadcast, e.g. 192.168.1.255
key_interval_ms = 150
audio_output = "tv_speakers"   # tv_speakers | audio_system | other | unknown
pin_policy = "warn"
text_submit = "input_end"      # or "enter"
evidence_strong = []           # e.g. ["rest_power_field"] once S8 proves it
```

## Tests

`cd hub && .venv/bin/pytest -q tests/test_tv_*.py` → **27 passed in ~7.5 s**, no warnings from
lane code, stable over repeated runs. Each test starts its own simulator on a free port range.

Covered: pairing stores token + cert pin (file mode 0600) and reconnects without a second prompt;
manual Allow emits `awaiting_allow`; deny; prompt timeout; revoked token → `unauthorized` and
token cleared; commands never raise a surprise prompt; cert pin warn/accept/enforce; reconnect
after a dropped socket and after sleep → wake; legacy ws:// without token; key pacing and
send-once; acked-but-ignored keys stay `sent_unverified`; volume set/readback/clamp/steps; no
UPnP and soundbar cases; mute setter and toggle fallback; launch verified, not installed, WS
fallback; app list via WS and via catalog probe; text with IME events and Enter submit; pointer;
power off → WoL → strong evidence → WS ready; REST linger stays weak evidence; MAC learned from
REST; unreachable TV fails fast; `TVDriver` protocol conformance; config/token-store formats.

Also checked by hand: the CLI end to end against `python -m sim`, and Python 3.11 syntax for every
lane file (`ast.parse(feature_version=(3, 11))`; no 3.11 interpreter is installed on the Mac).

## Deferred tonight

- Art Mode / Frame channel (`com.samsung.art-app`), long-press full off (OD-1: only if the set is a Frame).
- REST password input (`remoteControl/imeInput`): path is [U]; S1 step 8.
- SSDP rediscovery and MAC-based address tracking (DHCP reservation is the workaround).
- SmartThings cloud path for inputs (6.8 row 5).
- Per-app `text_method` learning and `hid_typing` (brain + exec lanes own those).
- Persisted per-TV profile (`timing`, `keys`, `apps` in 8.5): the driver takes these values from
  `SamsungConfig` instead.

## Known risks for the morning's real-TV test

1. **Everything in 8.1 is [U] until S1.** The sim mirrors `samsungtvws` shapes; the real set may differ
   (e.g. REST launch may need `PUT` on some firmware, app ids may not match the catalog, the REST
   `PowerState` field may be missing).
2. **Allow prompt timing.** If the TV takes >1.5 s to send `ms.channel.connect` even with a valid token,
   the state briefly shows `awaiting_allow` (cosmetic). Tune `prompt_detect_s`.
3. **Access Notification setting.** If it is "ask every time", each reconnect raises a prompt; set it to
   "First time only" (OD-6).
4. **WebSocket keepalive.** If the TV does not answer pings, aiohttp drops the socket every ~45 s and the
   manager reconnects. If that shows up, set `keepalive_s = 0`.
5. **WoL.** Needs the right MAC (wired vs wifi), "Power On with Mobile" / IP remote enabled, and the
   right broadcast address; the hub must be on the TV's subnet. Learned `wifiMac` is wifi only.
6. **Brain's prewarm** currently wraps `driver.connect()` in a 5 s timeout, which would cancel an
   in-progress first pairing; see the note in `CONTRACT_CHANGES.md` (use `driver.pair()` / `prewarm()`).
7. Key pacing default 150 ms is untested on the set (S1 step 5 measures it).
