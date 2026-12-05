# REPORT: web lane (phone web app)

Lane paths: `web/`, plus `hub/tests/test_web_app.py`. No other lane's files were edited, and nothing was committed.
Built against `docs/impl/HUB_API.md` (brain lane), which overrides plan 8.2 where they differ.

## What works (tested against the mock hub, not yet against the real brain)

A plain HTML/CSS/JS app with ES modules and no build step, served by the hub at `/`:

- **Pairing screen.** It accepts the 8-character console code (sent as `code`), the 128-bit secret, a
  pasted `https://…/#pair=` link, or an `rtv://pair?…&s=` QR payload. Opening the console's pairing link
  (`https://<hub>:8443/#pair=<secret>`) pre-fills the field, and the secret is then removed from the
  history. Credentials are kept in `localStorage`. An `E_AUTH` (on the WebSocket or a close code
  4401/1008) sends the phone back to pairing. There is a link to `/v1/cert.pem` with iOS trust steps.
- **Session** (`js/hub.js`). WebSocket at `/v1/ws`, with the credential in `session.hello` `body.credential` (HUB_API [DEV];
  never in the URL). It pings every 5 s, estimates the hub clock (`hub_ms + rtt/2`), puts `sent_hub_ms` and `ttl_ms` on
  every `cmd.*` and `nl.request`, and matches each request to its single terminal reply (`re`, or
  `utt` for `nl.result`). It reconnects with exponential backoff and sends `tv.prewarm` on connect.
- **Header state** from `state.update`: power, foreground app (id mapped to a name), volume and mute.
  A "Running: step N (from device)" banner has a Stop button (`nl.cancel`).
- **Quick controls:** Power (a tool `power{state}` when the state is known, otherwise a sheet asking
  On/Off), Home, Back, Play/Pause, Keyboard. Mute sends absolute `mute{on}` when the state is known,
  otherwise `toggle`, shown as "Toggled".
- **Volume:** a slider and number when `volume_mode:"absolute"` (`set_volume`), and − / mute / +
  only when it is relative.
- **Holds** (4.8): a tap fires on touch-down. Holding a repeatable key (volume, arrows, channel, rewind/ff) for 400 ms
  sends `down`, then `hold` every 100 ms, then `up` on release. Holds are also released on
  pointercancel, page hide, blur and lost capture.
- **Tabs:**
  - **D-pad:** up, down, left, right and OK.
  - **Swipe:** a swipe pad (one arrow per swipe, tap = OK, two-finger tap = Back) and a Pointer mode
    (moves coalesced per animation frame, tap = `cmd.pointer{click}`). If `caps.pointer` is false,
    the Pointer mode explains that taps send OK.
  - **Apps:** grid from `list_apps` (falls back to common app names), launched with `launch_app`.
  - **Inputs:** from `welcome.caps.inputs` labels (falls back to HDMI1–4/TV), plus "Open source list".
  - **More:** media keys, channel ±, info, menu, exit, source and a 0–9 keypad.
- **Typed commands:** `nl.request` (`source:"typed"`).
- **Hold-to-talk voice:** `webkitSpeechRecognition` with interim results shown live in the outcome
  line, and `listen.start`/`listen.stop`. On release it waits up to 1.5 s for the final text, then
  sends `nl.request` (`source:"speech"`, `partial:false`). It sends no `nl.final`, because HUB_API
  says the hub would act on it. If speech isn't supported or permission is denied, the app explains
  and points to the keyboard dictation mic.
- **Outcome line and Recent feed** (3.2, 3.4):
  - Shows "transcript → understood/result text" and a status badge that reads Done only for
    `verified`; otherwise Sent, Toggled, Failed, Not supported or Cancelled (with the reason).
  - **Didn't work?** appears for `sent_unverified`/`failed`. Tapping the line or a feed row puts the
    transcript back in the text field.
  - **Undo** sends `undo.text` as a new request. **Cancel** sends `nl.cancel` while a request is busy.
  - A multi-step plan shows each step's progress.
- **Prompts.**
  - `nl.confirm` and `nl.gate` open a bottom sheet with an expiry countdown, answered with
    `nl.answer{prompt_id, choice}`.
  - `nl.ask` sends the chosen option back as a new request, as HUB_API says.
  - "Cancel request" sends `nl.cancel`.
- **Keyboard to TV** (3.3, 6.9):
  - `kbd.open` → `kbd.state`. With the USB keyboard (`hid_typing`), each edit sends the whole
    field as `cmd.text` with an increasing `rev`, debounced by 50 ms. Enter sends `submit:true` and
    closes the keyboard (`kbd.close`).
  - With the TV keyboard (`network_text`), and until the hub names the method, nothing is sent
    while typing: some TVs (2020 TU7000) commit text at once and close their keyboard, so the
    first letter would end the entry. Enter (`submit:true`) or Done (`submit:false`) sends the whole
    text once. The sheet and the text stay until the hub answers; a failure shows the hub's
    `detail` ("The TV keyboard isn't open. …") so it can be fixed on the TV and sent again.
    Dismissing the sheet sends nothing. Check: `web/dev/e2e_kbd.mjs` against `web/dev/mockhub.py`.
  - Method control (Auto / TV keyboard / USB keyboard) → `kbd.set_method`.
  - A "Hide text" switch sets `secret:true`, and a field-type selector (user name, email, password,
    one-time code) drives iOS AutoFill.
  - Shows "Typed X of Y" when typing stops part-way. "Clear TV field" (`clear_first`) appears only
    for `hid_typing`.
  - Applies `max_len`, and enforces the charset only when it is "ascii".
  - When the TV opens its keyboard (`trigger:"tv"`), a small "TV keyboard is open: tap to type" pill
    appears. A settings switch opens the keyboard automatically instead.
  - `trigger:"flow"` with `prefill` opens the keyboard pre-filled.
- **Hub unreachable:** a banner says so and that the Samsung remote still works. "Check" runs a small
  connection doctor (`/v1/health`, session state, TV power). The settings sheet shows hub info, voice
  language and the doctor, and has "Forget this hub".
- **Add to Home Screen:** `manifest.webmanifest`, `apple-mobile-web-app-*` meta tags, an SVG icon,
  and 180/192/512 PNG icons (made by `web/dev/make_icons.py`, which needs no dependencies). Respects
  the iPhone safe area, has dark and light themes, and the page doesn't zoom or scroll sideways.

## Files

```
web/index.html            markup (pair screen, remote, sheets)
web/css/app.css           styles
web/js/proto.js           pure protocol helpers (ULID, clock, envelopes, state, labels, pairing parse, gestures)
web/js/hub.js             HubClient: pairing + WebSocket session (runs in browser and node)
web/js/voice.js           hold-to-talk wrapper around webkitSpeechRecognition
web/js/app.js             DOM wiring
web/manifest.webmanifest, web/icons/*, web/package.json ("type":"module" for node tests)
web/dev/mockhub.py        mock hub speaking HUB_API.md (pairing, session, keys/holds, tools, kbd, NL with plan/confirm/ask/flow)
web/dev/e2e_cdp.mjs       headless-Chrome (CDP) end-to-end driver against the mock hub
web/dev/make_icons.py     regenerates PNG icons
web/tests/*.test.mjs      node tests (unit + HubClient integration)
hub/tests/test_web_app.py pytest wrapper: static checks, node --check, node tests, integration vs mock hub
```

## How to run

- Real hub (once brain lands): `cd hub && .venv/bin/python -m remotetv --config config.toml`. Then
  open `https://<hub-ip>:8443/` in iPhone Safari, or scan the console's link. Accept or install the
  certificate, pair, and optionally Add to Home Screen.
- Without the brain: `hub/.venv/bin/python web/dev/mockhub.py --port 8080 --secret DEMO-1234`, then
  open `http://localhost:8080/#pair=DEMO-1234`. Commands to try:
  - "volume 20", then Undo
  - "open netflix"
  - "turn on game mode" (confirm sheet)
  - "play something" (`nl.ask`)
  - "search youtube" (keyboard opens with prefill)
  - "busy" (`E_BUSY`)

## Tests and results

`cd hub && .venv/bin/pytest -q tests/test_web_*.py` gives **12 passed**:

- **Static checks:** every referenced file exists, the manifest and icons are valid, every `#id`
  used in `app.js` exists in the HTML, every `data-key` is a known logical key, and nothing loads
  from the network.
- `node --check` on all modules.
- **12 node unit tests:** ULID, hub clock, envelope ttl/`sent_hub_ms`, state normalisation and
  `volume_mode`, outcome labels, error text, pairing-input parsing, app extraction, gestures, inputs
  from caps.
- **16 integration tests** of HubClient against the mock hub:
  - pairing: bad code, good code
  - welcome, state updates, ping/clock, ttl
  - holds, `list_apps`, launch
  - typed NL with undo; confirm flow; cancel
  - error rejection
  - keyboard revisions and method
  - credential only in hello, never in the URL
  - revoked credential, disconnect

Also run by hand: `web/dev/e2e_cdp.mjs` drove the real page in headless Chrome at iPhone size with
touch emulation. All of these were checked and the console had no errors:

- pair from the link
- key tap updates volume
- 1 s hold → `tap, down, hold×5, up`
- typed "volume 20" → "Done", then Undo
- confirm sheet → answered → 3 steps "Sent"
- apps grid → launch Netflix → header shows Netflix
- inputs labelled from caps
- swipe right and tap → `right, ok`
- keyboard revisions and submit
- flow keyboard prefill
- reload stays paired

The Chrome extension could not reach the local server, so CDP was used instead.

## Not tested

- Not run against the real brain server: when I finished, `hub/remotetv/__main__.py` and the
  API server did not exist yet. I checked the brain's code by reading it: `api/auth.py` accepts
  `secret` or `code` (normalized), and `core/keys.py` has every logical key the app sends,
  including digits `0`–`9`.
- Voice was not exercised in a real browser (headless Chrome has no speech engine). It needs a quick
  check on the iPhone in the morning.
- iOS Safari specifics (`touch-action`, haptics, safe areas) need a real-device check.

## Deferred (per brief, or simplest-thing-first)

- Early commit (`partial:true` streaming plus `nl.early`): OD-23, off by default. Only final text is sent.
- Volume ducking while talking, and server-side speech (`audio.*`).
- Lock-screen / Control Center control and the quick credential (native-only, 7.3). The web app
  stores but never uses `quick_credential`.
- "Add a phone" QR from an owner's phone (3.5), members and roles, `remember` method per app (owner),
  teach mode, "Finish setup" questions, and the TV-settings checklist.
- Haptics: iOS Safari has no `navigator.vibrate`. It is called where available and ignored otherwise.
- Bonjour discovery: the app is served by the hub, so its address is the page's address.
- No service worker, because the self-signed certificate makes it unreliable. The app needs the hub
  to be reachable anyway.

## Known risks / integration points to verify in the morning

1. **Self-signed TLS on iOS.**
   - Safari will show a warning. WSS to a self-signed origin generally works once the page's warning
     has been accepted, but installing and trusting `/v1/cert.pem` is the dependable path, and Home
     Screen apps in particular may need the trusted certificate.
   - Speech recognition requires a secure context, so plain HTTP on the phone means no voice.
2. **`nl.ask` semantics.** HUB_API says "the chosen option is sent back as a new request". The app
   sends it as a new `nl.request` and does not send `nl.answer`. If the brain instead expects
   `nl.answer` for asks, this is a two-line change in `showPrompt` (`js/app.js`).
3. **`webkitSpeechRecognition` on iOS** may send audio to Apple's servers. That is not "Local only"
   (9.7), so the app should say so if Local-only mode matters. It also needs the Speech Recognition
   and microphone permissions, and the app explains when they are blocked.
4. **The hub's Origin check:** the app is same-origin, so it should pass. If the hub is opened by IP
   and the hub's own-origin computation differs (for example a port mismatch behind a proxy), the
   WebSocket will be refused with 403.
5. **Swipe pad thresholds** (30 px swipe, 12 px / 350 ms tap) and the 400 ms hold delay are first
   guesses to tune on the phone.
6. The mock hub's TV model is deliberately tiny. Behaviour around real `sent_unverified` and
   preemption depends on the brain.
