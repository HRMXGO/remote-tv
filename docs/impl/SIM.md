# Samsung TV simulator (`sim/`)

Owner: `tv` lane. A fake Samsung Tizen TV that speaks the wire shapes of plan 8.1 (WSS remote,
REST, UPnP RenderingControl, Wake-on-LAN). It is a test double: what the real set accepts is
settled by spike S1 on the owner's TV.

## Run

```bash
cd <repo root>
hub/.venv/bin/python -m sim --port-base 18000            # add -v to log every key
hub/.venv/bin/python -m sim --port-base 18000 --host 0.0.0.0   # reachable from the LAN
```

Needs `aiohttp` (in `hub/.venv`) and the `openssl` binary (used once at start to make a
throw-away self-signed certificate for the WSS port; `--no-tls` serves plain `ws://`).

## Ports (B = `--port-base`, default 18000)

| Port | Real TV | What |
|---|---|---|
| B+0 (18000) | n/a | Control API for tests (JSON over plain HTTP), always up |
| B+1 (18001) | 8001 | REST `GET /api/v2/`, `GET/POST/DELETE /api/v2/applications/<id>`; legacy `ws://` remote (no token) |
| B+2 (18002) | 8002 | **WSS** remote `/api/v2/channels/samsung.remote.control?name=<b64>&token=<t>` |
| B+197 (18197) | 9197 | UPnP `GET /dmr` description, `POST /upnp/control/RenderingControl1` (Get/SetVolume, Get/SetMute) |
| B+9 (18009, UDP) | 9 | Wake-on-LAN listener. Wakes on a magic packet for `02:00:5E:10:00:01` (wifi) or `02:00:5E:10:00:02` (wired) after `--wake-delay` |

In **standby** the REST, WSS and UPnP listeners are closed (connection refused), like a sleeping
set. `--rest-linger N` keeps REST answering N seconds after power-off (real sets: about 60 s).

## Token / pairing flow

1. Client opens the WSS URL with a base64 `name` and no (or an unknown) `token`.
2. The sim "shows the Allow prompt" according to `--pairing`:
   - `auto` (default): accepts after `--allow-delay` (0.3 s)
   - `manual`: waits up to 30 s for `POST /_sim/allow` or `POST /_sim/deny`
   - `deny`: sends `{"event":"ms.channel.unauthorized"}` and closes
   - `timeout`: says nothing for 30 s, then closes
3. On accept: `{"event":"ms.channel.connect","data":{"clients":[...],"id":"...","token":"12345678"}}`
   then `{"event":"ms.channel.ready"}`. The token is bound to the client name; reconnecting with
   the same name + token skips the prompt. `POST /_sim/tokens/clear` revokes all tokens.

## Behaviour

- Keys (`ms.remote.control` / `SendRemoteKey`): `KEY_VOLUP/VOLDOWN` step volume, `KEY_MUTE`
  toggles, `KEY_POWER` goes to standby, `KEY_HOME` clears the foreground app, `KEY_SOURCE`/`KEY_HDMI`
  cycle sources, `KEY_HDMI1..4` select, `KEY_ENTER` submits an open keyboard, `KEY_RETURN` closes it.
  Every key is logged (`ignored: true` if `--ignore-keys` lists it: acknowledged but ignored).
- Text: `SendInputString` replaces the keyboard field only while the IME is open
  (`POST /_sim/ime {"open":true}` emits `ms.remote.imeStart` to clients); `SendInputEnd` submits
  and emits `ms.remote.imeEnd`.
- Pointer: `ProcessMouseDevice` `Move` accumulates a position.
- Apps: REST POST and WS `ed.apps.launch` launch (visible after 0.2 s); REST GET returns
  `{"id","name","running","version","visible"}` or 404; `ed.installedApp.get` answers with
  `data.data` (disable with `--no-installed-apps`, like newer sets).
- Installed app ids (candidates from community lists, unverified): YouTube `111299001912`,
  Netflix `3201907018807`, Prime Video `3201910019365`, Disney+ `3201901017640`,
  Apple TV `3201807016597`, Spotify `3201606009684`, Hulu `3201601007625`, Plex `3201512006963`,
  YouTube TV `3201707014489`, Internet `org.tizen.browser`.

## Control API (B+0)

| Call | Effect |
|---|---|
| `GET /_sim/state` | power, volume, muted, source, foreground, ime_open, text_field, submitted, pointer, apps, paired clients, cert sha256 |
| `GET /_sim/log?since=<seq>` | event log (keys, text, launches, UPnP, WoL, pairing) |
| `POST /_sim/log/clear` | clear the log |
| `POST /_sim/power {"state":"on"\|"standby"}` | change power |
| `POST /_sim/pairing {"mode":"auto"\|"manual"\|"deny"\|"timeout"}` | change pairing behaviour |
| `POST /_sim/allow`, `POST /_sim/deny` | answer pending prompts (manual mode) |
| `POST /_sim/tokens/clear` | forget all tokens |
| `POST /_sim/ime {"open":true}` | open/close the on-screen keyboard (emits IME events) |
| `POST /_sim/volume {"level":30,"muted":false}` | set volume state directly |
| `POST /_sim/faults {...}` | `ignore_keys` (list), `key_latency`, `wake_delay`, `rest_linger`, `allow_delay`, `installed_app_list`, `upnp`; real 2020 TU7000 behaviour: `silent_connects` (next N remote sockets open but get no answer, as while booting), `text_needs_broadcast` (text lands only after a `custom.remote.textReceived` in the same keyboard session), `commit_on_text` (text is committed and the field closes with `ms.remote.imeDone`) |

## In-process use (pytest)

```python
import sys; sys.path.insert(0, "<repo root>")
from sim import SamsungSim, SimOptions
sim = SamsungSim(SimOptions(port_base=23000, wake_delay=0.2)); await sim.start(); ...; await sim.stop()
```

## Pointing the hub's TV driver at the sim

```python
from remotetv.tv import SamsungConfig, SamsungTVDriver, TokenStore
cfg = SamsungConfig.for_sim(18000)          # host 127.0.0.1, ports B+1/B+2/B+197, WoL to 127.0.0.1:B+9
drv = SamsungTVDriver(cfg, TokenStore("/tmp/tv_tokens.json"))
```

Or in `config.toml` (`[tv]` keys map 1:1 onto `SamsungConfig`, see `docs/impl/REPORT_tv.md`):

```toml
[tv]
host = "127.0.0.1"
rest_port = 18001
ws_port = 18002
upnp_port = 18197
wol_host = "127.0.0.1"
wol_port = 18009
mac_wireless = "02:00:5E:10:00:01"
```
