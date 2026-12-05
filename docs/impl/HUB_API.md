# Hub API (concrete, v1) — published by the `brain` lane

Follows plan 8.2. This file is the concrete contract for `web/` and `ios/`. Where this
document and plan 8.2 differ, **this document wins for tonight's build**; every
deviation is marked **[DEV]** with the reason.

## Transport

- HTTPS + WSS on port **8443** (configurable). Self-signed certificate generated on first
  boot into `<data_dir>/tls/`. `GET /v1/cert.pem` serves the public certificate (no auth) so
  the owner can install/trust it on the iPhone; `GET /v1/health` returns its SHA-256.
- Dev mode: `[server] tls = false` serves plain HTTP (same paths). Speech recognition in
  Safari needs a secure context, so use TLS on the phone.
- The phone web app is served as static files at `/` (from `web/`). `/index.html` etc.
  need no credential.
- WebSocket: `wss://<hub>:8443/v1/ws`.
- **Host allowlist** (9.3): `Host` must be an IP literal of the hub, `<hub-id>.local`,
  `localhost`, `127.0.0.1`, or a name listed in `[server] allowed_hosts`; otherwise HTTP 421.
- **[DEV] Origin.** Plan 9.3 refuses any request with an `Origin` header. Because the web app
  is served by the hub itself, a request whose `Origin` equals the hub's own origin
  (`https://<Host>`) is accepted; any other `Origin` gets 403 `E_FORBIDDEN`. No CORS headers.

## Credentials

`Authorization: Bearer <full_credential>` on HTTPS calls and (native app) on the WS upgrade.

**[DEV] Browsers cannot set headers on a WebSocket upgrade.** So the WS also accepts the
credential in the first frame, `session.hello`, as `body.credential`. Until a session is
authenticated, any other frame gets `error` `E_AUTH` and the socket is closed. Credentials
are never put in URLs.

## Pairing (9.1, simplified for tonight)

The software hub opens a 5-minute pairing window when no phone is paired yet, when started
with `--pair`, when the operator types `pair` on the hub console, or on `SIGUSR1`. The
console prints:

```
PAIRING OPEN for 300 s
  code:   K7QM-3XPD
  link:   https://192.168.1.20:8443/#pair=Zm9vYmFyYmF6cXV4MTIzNA
  qr:     rtv://pair?h=hub_3f2a&a=192.168.1.20&p=8443&c=<cert_sha256>&s=Zm9vYmFyYmF6cXV4MTIzNA
```

Either the 128-bit `secret` (from the link / QR) or the 8-character human `code` (**[DEV]**:
easier to type on a phone; 40 bits, protected by the rate limit + 5-minute single-use window)
is accepted, once. All phones paired tonight get `role: "owner"` (members deferred).

```
POST /v1/pair            (no credential; rate-limited 5/min then 10-min lockout)
{"secret":"Zm9vYmFyYmF6cXV4MTIzNA","device_name":"Pat's iPhone"}
   or
{"code":"K7QM-3XPD","device_name":"Pat's iPhone"}

200 {"device_id":"dev_8c1d2e","role":"owner","full_credential":"<base64url 256 bits>",
     "quick_credential":"<base64url 256 bits>","hub_id":"hub_3f2a","tv_id":"tv_01"}
401 {"code":"E_AUTH","msg":"bad or expired pairing secret","retryable":false}
429 {"code":"E_RATE","msg":"too many attempts","retryable":true}
```

The hub stores only SHA-256 hashes of credentials.

## One-shot HTTPS

| Call | Auth | Body | Response |
|---|---|---|---|
| `GET /v1/health` | none | — | `{"hub_id":"hub_3f2a","version":"0.1.0","pairing_open":false,"cert_sha256":"ab12…"}` |
| `GET /v1/cert.pem` | none | — | PEM text |
| `POST /v1/pair` | none | above | above |
| `GET /v1/state` | full (all) / quick (power, volume, mute) | — | the `state.update` body |
| `POST /v1/command` | full | `{"id":"<ULID>","kind":"text","text":"mute"}` / `{"id":…,"kind":"key","key":"volume_up"}` / `{"id":…,"kind":"tool","tool":"set_volume","args":{"level":20}}` | the final `nl.result` / `cmd.result` body (5 s deadline; a prompt ⇒ `status:"needs_confirmation"`) |
| `POST /v1/quick` | quick or full | `{"id":"<ULID>","action":"mute_toggle"}`; actions `mute_toggle`, `play_pause`, `pause`, `volume_up`, `volume_down` | `{"status":"sent_unverified","state":{"mute":null,"volume":18}}` |
| `GET /v1/apps` **[DEV, extra]** | full | — | `{"apps":[{"app_id":"3201907018807","name":"Netflix"},…]}` |

HTTPS errors use the 8.2 codes as JSON: `{"code":"E_AUTH","msg":"…","retryable":false}`.

## WebSocket envelope

One JSON text frame per message, ≤ 64 KiB:

```json
{"v":1,"t":"<type>","id":"<ULID, app-chosen>","sent_hub_ms":1796400000123,"ttl_ms":1500,"body":{}}
```

Hub replies carry `"re":"<id answered>"`. Every `cmd.*`/`nl.request` gets exactly one terminal
reply (`cmd.result`, `nl.result`, or `error`) — except `cmd.key` with `action:"hold"` and
pointer moves, which get none. A repeated `id` within 60 s returns the stored result and
executes nothing (4.6). `sent_hub_ms` is optional (age counted from receipt without it);
`ttl_ms` defaults to 1500 for keys, 5000 for tools/NL.

### Session

```json
→ {"v":1,"t":"session.hello","id":"01J…A","body":{"proto":[1],"app_version":"web-0.1","device_name":"Pat's iPhone","locale":"en-US","credential":"<full_credential>"}}
← {"v":1,"t":"session.welcome","re":"01J…A","body":{"proto":1,"hub_id":"hub_3f2a","hub_version":"0.1.0","tv_id":"tv_01","role":"owner","device_id":"dev_8c1d2e","hub_ms":1796400000123,"caps":{"keys":["power","volume_up",…],"tools":["power","set_volume",…],"volume_mode":"absolute","text_methods":["network_text"],"pointer":false,"tier2":true,"inputs":[{"port":"HDMI1","label":"PlayStation"}]}}}
   … followed immediately by a state.update
→ {"v":1,"t":"ping","id":"01J…B"}
← {"v":1,"t":"pong","re":"01J…B","body":{"hub_ms":1796400005123}}
→ {"v":1,"t":"tv.prewarm","id":"01J…C"}          (no reply; a state.update follows)
```

The app's hub-clock estimate is `pong.hub_ms + rtt/2`; put it in `sent_hub_ms`.

### state.update (hub → app; on change, ≤ 4/s, and every 5 s poll)

```json
{"v":1,"t":"state.update","body":{
  "tv_id":"tv_01",
  "power":  {"value":"on","source":"samsung_rest","evidence":"strong","age_ms":420},
  "app":    {"value":"3201907018807","source":"hub_launch","age_ms":9000},
  "input":  {"value":null,"source":null,"age_ms":null},
  "audio_output":{"value":"tv_speakers","source":"config","age_ms":0},
  "volume": {"value":18,"source":"upnp","age_ms":420},
  "mute":   {"value":false,"source":"upnp","age_ms":420},
  "volume_mode":"absolute",
  "channels":{"samsung_ws":"ok","samsung_rest":"ok","upnp":"ok","executor":"absent"},
  "running":null,
  "ai":"ready"}}
```

`value` is `null` when unknown (show "unknown", never guess). `volume_mode` is `"absolute"`
(show slider + number) or `"relative"` (show − / mute / + only). `running` is
`{"request_id":"…","device_name":"…","step":2}` while a sequence runs.

`ai` is the free-form-sentence AI when the hub starts it on demand (`[ai.wake]`, RUNBOOK C):
`"ready"`, `"starting"` (loading, a couple of minutes), `"off"` (asleep; `off` too until the AI
computer first answers), `"failed"` (couldn't start), `"unreachable"` (AI computer off or
offline), or `"none"` (the hub doesn't manage it: no `[ai.wake]`; `caps.tier2` says whether there
is an AI at all). Opening a session wakes it; the hub keeps it awake while a session sends commands
(`[ai.wake] active_window_s`, 30 min; `ping` and `tv.prewarm` don't count), so a remote left open
and unused turns `"off"` after the AI computer's own idle time. A change is pushed as a `state.update`. Simple
phrases (Tier 1) never depend on it. Not in the quick credential's reduced state.

### Tier 0 keys

```json
→ {"v":1,"t":"cmd.key","id":"01J…D","sent_hub_ms":1796400006000,"ttl_ms":1500,"body":{"key":"volume_up","action":"tap"}}
← {"v":1,"t":"cmd.result","re":"01J…D","body":{"status":"sent_unverified","channel":"samsung_ws","timings_ms":{"queued":1,"emitted":9}}}
```

Logical keys: `power` (smart: on-sequence unless strongly on, then off), `power_on`,
`power_off`, `volume_up`, `volume_down`, `mute`, `home`, `back`, `exit`, `ok`, `up`, `down`,
`left`, `right`, `menu`, `settings`, `source`, `info`, `guide`, `play`, `pause`,
`play_pause`, `stop`, `rewind`, `fast_forward`, `channel_up`, `channel_down`, `0`…`9`.

Press-and-hold (4.8): `{"key":"down","action":"down","hold_id":"h1"}` sends the first tap
and replies `cmd.result`; then send `{"action":"hold","hold_id":"h1"}` every 100 ms (no reply;
each grants ≤ 2 further repeats, credits expire 300 ms after the last refresh);
`{"action":"up","hold_id":"h1"}` stops at once and replies
`cmd.result` with `data.repeats`. Cap: 5 s, 15 steps for `volume_up`. Send `up` on touch end
and when the page is hidden. A Tier 0 key cancels a running NL sequence (`reason: "preempted"`).

### Tools (8.3) from buttons

```json
→ {"v":1,"t":"cmd.tool","id":"01J…E","body":{"tool":"launch_app","args":{"app":"Netflix"}}}
← {"v":1,"t":"cmd.result","re":"01J…E","body":{"status":"verified","channel":"samsung_rest","detail":"Netflix is open","data":{}}}
→ {"v":1,"t":"cmd.tool","id":"01J…F","body":{"tool":"list_apps","args":{}}}
← {"v":1,"t":"cmd.result","re":"01J…F","body":{"status":"verified","channel":null,"detail":"","data":{"apps":[{"app_id":"111299001912","name":"YouTube"}]}}}
```

Tools: `power{state:on|off}`, `set_volume{level}`, `adjust_volume{delta}`,
`mute{on:true|false|"toggle"}`, `switch_input{source}`, `launch_app{app,content}` (name or id),
`list_apps{}`, `search_app{app,query}`, `type_text{text,submit}`,
`press_keys{keys[],repeat,interval_ms}`, `media_control{action}` (play, pause, play_pause,
stop, rewind, fast_forward), `set_channel{number|direction}`, `get_state{}`.
`navigate_menu` and `run_macro` return `unsupported` tonight (teach mode deferred).

`launch_app.content` is optional launch data for the app (a deep link). Omitted or `null`: a
plain launch (REST, then the WebSocket on error). A string goes as the WebSocket launch's
`metaTag` with `action_type` `DEEP_LINK`, because REST can't carry launch data. It must be one
non-empty line of at most 512 characters, else `E_BAD_REQUEST`. Only a direct `cmd.tool` may set
it: Tier 1 and the AI's `content` is dropped (a plain launch). What each app accepts is
undocumented and is tested per app; the step result shows `deep_link: true`, not the payload.

```json
→ {"v":1,"t":"cmd.tool","id":"01J…H","body":{"tool":"launch_app","args":{"app":"YouTube","content":"v=<video id>"}}}
```

### Natural language (typed or voice)

```json
→ {"v":1,"t":"nl.request","id":"01J…G","ttl_ms":5000,"body":{"utt":"u7","text":"volume 20","source":"speech","locale":"en-US","partial":false}}
← {"v":1,"t":"nl.route","re":"01J…G","body":{"utt":"u7","tier":1,"understood":"Set volume to 20"}}
← {"v":1,"t":"nl.plan","re":"01J…G","body":{"utt":"u7","steps":[{"n":1,"summary":"Set volume to 20"}]}}
← {"v":1,"t":"nl.progress","re":"01J…G","body":{"utt":"u7","n":1,"status":"verified"}}
← {"v":1,"t":"nl.result","re":"01J…G","body":{"utt":"u7","status":"verified","text":"Volume is 20","steps":[{"n":1,"status":"verified","channel":"upnp","detail":"volume 20"}],"timings_ms":{"route":1,"total":180},"undo":{"text":"undo","understood":"Set volume back to 12"}}}
```

- `partial:true` frames are stored; the hub acts on `nl.final {utt,text}` or, 2 s after the
  last partial with no final, on the last partial (8.2). Early commit is **off** (OD-23).
- `nl.result.status` ∈ `verified`, `sent_unverified`, `failed`, `unsupported`,
  `needs_confirmation`, `cancelled` (+ `reason`: `preempted`, `prompt_timeout`, `user`,
  `superseded`). `text` is a one-line human summary to show in the outcome feed.
- Undo: send `{"t":"nl.request","body":{"utt":"u8","text":"undo","source":"typed"}}`.
- One NL request runs, one may wait; a third gets `error` `E_BUSY`.
- Cancel: `{"t":"nl.cancel","id":"…","body":{"utt":"u7"}}` → `nl.result` `cancelled`.
- Tier 2 (LLM) is used when Tier 1 declines; `nl.route.tier` is `2`. If no LLM is
  configured/reachable: `nl.result` `failed`, `text:"I couldn't turn that into a safe action"`.
  With `[ai.wake]`, a sentence that found no model awake asks the AI computer to start it and
  `text` says what is happening ("The AI is waking up (a couple of minutes). …", "The AI just
  became ready. Please try again.", "The AI couldn't start. …", "The AI computer is off or
  offline. …").

### Prompts

```json
← {"v":1,"t":"nl.confirm","re":"01J…H","body":{"utt":"u9","prompt_id":"p_12","text":"Raise volume from 15 to 80?","options":["yes","no"],"expires_ms":30000}}
→ {"v":1,"t":"nl.answer","id":"01J…I","body":{"prompt_id":"p_12","choice":"yes"}}
```

`nl.ask` (from the model's `ask_user`) has the same shape with free options; the chosen
option is sent back as a new request. Timeouts: confirm/ask 30 s → `cancelled`
(`prompt_timeout`).

### Keyboard (6.9)

```json
→ {"v":1,"t":"kbd.open","id":"01J…J","body":{}}
← {"v":1,"t":"kbd.state","re":"01J…J","body":{"open":true,"trigger":"user","method":"network_text","reason":"no USB keyboard on this hub","constraints":{"charset":"any","max_len":256},"kbd_session":"k3"}}
→ {"v":1,"t":"cmd.text","id":"01J…K","body":{"kbd_session":"k3","rev":4,"text":"lo-fi be","submit":false,"secret":false,"clear_first":false}}
← {"v":1,"t":"cmd.result","re":"01J…K","body":{"status":"sent_unverified","channel":"samsung_ws","typed":8,"of":8}}
→ {"v":1,"t":"kbd.set_method","id":"01J…L","body":{"method":"hid_typing"}}
← {"v":1,"t":"kbd.state", …}
→ {"v":1,"t":"kbd.close","id":"01J…M","body":{}}
← {"v":1,"t":"kbd.state","re":"01J…M","body":{"open":false, …}}
```

Always send the **whole** field text with an increasing `rev`. A stale rev (a newer one
already arrived) is answered `cancelled` with `reason:"superseded"`. `secret:true` text is
never logged or sent to a model. The hub may push `kbd.state` with `trigger:"flow"` and
`prefill` after `search_app` (no recipe yet): open the keyboard with that text.

### Pointer

`{"t":"cmd.pointer","body":{"dx":10,"dy":-4}}` (no reply) or `{"body":{"click":true}}`
(`cmd.result`). Without a pointer channel the click is sent as `ok` and moves are ignored;
`caps.pointer` says which.

### Errors

```json
{"v":1,"t":"error","re":"01J…","body":{"code":"E_EXPIRED","msg":"age 2140 ms, ttl 1500 ms","retryable":false}}
```

Codes per plan 8.2: `E_AUTH`, `E_FORBIDDEN`, `E_PROTO_VERSION`, `E_BAD_REQUEST`, `E_EXPIRED`,
`E_BUSY`, `E_RATE`, `E_UNSUPPORTED`, `E_NOT_FOUND`, `E_TV_UNREACHABLE`, `E_CHANNEL_DOWN`,
`E_PROVIDER`, `E_INTERNAL`.

## Running a hub for front-end work (no TV needed)

```
cd hub && .venv/bin/python -m remotetv --config ../hub/config.example.toml --fake-tv --no-tls --pair
```

`--fake-tv` uses an in-memory Samsung stand-in (volume, mute, apps, power); `--no-tls`
serves `http://localhost:8443/`. Against the simulator: `[tv] host="127.0.0.1"` and
`port_base = 18000` (see `docs/impl/SIM.md`).
