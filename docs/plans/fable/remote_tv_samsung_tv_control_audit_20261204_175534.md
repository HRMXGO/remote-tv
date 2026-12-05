# Remote TV: Samsung TV control audit

Domain audit 1 of 5. Planner folder: `docs/plans/fable/`. Desk research only; nothing here was tested on hardware.

**Evidence legend.** **[V]** = confirmed in a cited source read during this audit. **[U]** = unverified (from memory, inference, or forum hearsay); must be settled in the Phase 0 spike before the design depends on it.

## 1. Scope

What a device on the home LAN can do to, and read from, a Samsung Tizen TV: protocols, ports, pairing, power-on, inputs, apps, text entry, readable state, model-year variation, latency, and hard limits. Out of scope: implementing the pre-2016 Orsay protocols, Frame Art Mode features, Samsung monitors.

## 2. Sources consulted

| # | Source | Used for |
|---|---|---|
| S1 | Samsung, "Consumer IP Control Worksheet" (as of 2023), https://image-us.samsung.com/SamsungUS/samsungbusiness/tv-ci-resources/Samsung-IP-Control.pdf | Samsung's own power-on, settings and pairing guidance |
| S2 | Home Assistant `samsungtv` docs, https://www.home-assistant.io/integrations/samsungtv | Supported models, WoL, subnet limit, access notification, UPnP |
| S3 | `samsungtvws` library, https://github.com/xchwarze/samsung-tv-ws-api and `samsungtvws/remote.py` | Exact WebSocket and REST command shapes |
| S4 | Samsung support, USB/Bluetooth keyboard page, https://www.samsung.com/in/support/tv-audio-video/how-to-connect-a-usb-keyboard-in-samsung-smart-tv/ | Keyboard key map (used by the HID channel) |
| S5 | SmartThings PAT change announcement and token docs, https://community.smartthings.com/t/changes-to-personal-access-tokens-pat/292019 , https://developer.smartthings.com/docs/service-integrations/token-management | Cloud API auth constraints |
| S6 | Home Assistant SmartThings docs, https://www.home-assistant.io/integrations/smartthings ; SmartThings forum on `samsungvd.*`, https://community.smartthings.com/t/samsung-tv-capabilities-samsungvd-ambient/268102 | Which TV capabilities the cloud exposes |
| S7 | Community reports on `KEY_HDMI1..4`: https://lists.mythtv.org/pipermail/mythtv-users/2021-May/407065.html , https://discourse.nodered.org/t/samsung-tv-node-key-custom/31151 , https://community.home-assistant.io/t/samsung-smart-tv-swapping-too-hdmi1-4-per/629187 | Input-switching limits |
| S8 | openHAB Samsung TV binding thread (2024 TV reports), https://community.openhab.org/t/samsung-tv-binding-beta/130551 ; Samsung developer forum DU8300 thread, https://forum.developer.samsung.com/t/issue-with-websocket-remote-control-on-samsung-tv-model-ua55du8300ulxl/40467 | Evidence on 2024 models (mixed) |
| S9 | Samsung community WoL threads, e.g. https://us.community.samsung.com/t5/LED-and-OLED-TVs/Unable-to-turn-my-Samsung-Model-QN55S95FAFXZA-TV-on-using-Wake/td-p/3473248 , https://eu.community.samsung.com/t5/tv/frame-32-quot-2022-wifi-turns-off-in-standby-smartthings-can-t/td-p/5620414 | WoL unreliability by model |
| S10 | Home Assistant forum, implicit WoL deprecation (March 2026), https://community.home-assistant.io/t/samsungtv-wake-on-lan-deprecated-why/995502 | Ecosystem direction on WoL |
| S11 | `ha-samsungtv-smart`, https://github.com/ollo69/ha-samsungtv-smart ; openHAB logs showing `http://<tv>:9197/dmr` | UPnP port, SmartThings as second channel |
| S12 | Samsung developer docs, remote keys and IME, https://developer.samsung.com/smarttv/develop/guides/user-interaction/remote-control.html , https://developer.samsung.com/SmartTV/develop/guides/user-interaction/keyboardime.html | App-side key handling, IME behaviour with a physical keyboard |

## 3. State of the art and constraints

### 3.1 Interface inventory

| Interface | Transport | Auth | Can do | Can read | Confidence |
|---|---|---|---|---|---|
| WebSocket remote (`samsung.remote.control` channel) | `ws://tv:8001` (2016), `wss://tv:8002` (2017+) | On-TV "Allow" popup, then a token | Keys with `Click`/`Press`/`Release`; text into the active on-screen keyboard (`SendInputString`, base64, then `SendInputEnd`); pointer move (`ProcessMouseDevice`); app launch (`ed.apps.launch`, `DEEP_LINK` or `NATIVE_LAUNCH` plus `metaTag`); open browser at URL | Installed apps (`ed.installedApp.get`); keyboard start/end events | Command shapes [V] S3. URL path and event names `ms.remote.imeStart/imeUpdate/imeEnd` [U] |
| REST | `http://tv:8001/api/v2/` | None for reads | `POST/DELETE/PUT /applications/{id}` = run, close, install | Device info (model, name, MAC, token support, power state on newer sets); per-app status | Method list [V] S3. Field names `TokenAuthSupport`, `PowerState`, `visible` [U] |
| UPnP MediaRenderer | `http://tv:9197/dmr` | None | `SetVolume`, `SetMute` | `GetVolume`, `GetMute`, change events | Port and service [V] S11; "if the TV supports UPnP" [V] S2 |
| Wake-on-LAN | UDP broadcast magic packet | None | Power on from network standby | Nothing | [V] S1, S2 |
| SmartThings cloud | HTTPS `api.smartthings.com` | OAuth (PATs last 24 h since Dec 2024) | switch on/off, set volume, mute, input source, picture mode, sound mode | Same attributes | Auth [V] S5; capability set per TV varies [V] S6 |
| Samsung integrator "IP Control" | Undisclosed in the public worksheet; "one time port address change" in 2020 | "IP Remote" enabled, on-TV Allow | Partner drivers (9 control partners) | Unknown | Existence and settings [V] S1; protocol details [U] |
| DIAL (YouTube, Netflix) | HTTP, port [U] | None | Launch with a content parameter | App running state | [U] |
| Legacy | Encrypted v1 with PIN (2014 H, some 2015 J); port 55000 (pre-2014) | PIN | Keys | Little | [V] S2, S3; out of MVP scope |

Not usable as control paths: AirPlay 2 (casting only; Samsung TVs do not appear in Apple Home, per 2019 reporting [U] for current models). A Tizen companion app on the TV cannot see or overlay other apps [U].

### 3.2 Pairing and tokens

- First connection shows a permission prompt on the TV; a denied or timed-out prompt is an error the client must handle [V] S3.
- Newer TVs default to asking on every connection. Fix: Settings > General > External Device Manager > Device Connection Manager > Access Notification = "First time only", and prune the Device List [V] S2, S3.
- The token is bound to the client name presented [U]. Changing the name forces a new prompt.
- The TV's secure port uses a self-signed certificate [U]; clients cannot validate it against a public CA.
- "Samsung Smart TVs do not allow WebSocket connections across different subnets or VLANs" [V] S2. The brain must sit on the TV's subnet.

### 3.3 Power (Samsung's own words, S1)

- "Samsung TVs use WoL for Power On."
- Off for less than about 1 minute: the IP server may still be alive and accept commands.
- Off for more than about 1 minute: "the TV will go offline and will no longer accept IP commands." A WoL packet "must be sent."
- "It's suggested to send BOTH the IP Power ON and WoL."
- Required settings: Network > Expert Settings > **Power On With Mobile = ON** and **IP Remote = Enable** (2022+ under Connection; 2021 and older under General).
- Most common failure: wrong MAC. Wired and wireless MACs differ.
- Keeping Bixby in standby (far-field voice models) can keep the IP server open.
- Community evidence shows WoL failing on specific models or after long standby, especially on Wi-Fi [V as reports] S9. Home Assistant is deprecating its implicit WoL in favour of user-defined turn-on actions [V] S10.
- `KEY_POWER` is a toggle [U but widely observed]. There is no discrete network power-on key.

### 3.4 Inputs

- Documented keys: `KEY_SOURCE`, `KEY_HDMI`, `KEY_TV` [V] S2. Discrete `KEY_HDMI1..4` are reported to return success and do nothing on many sets; `KEY_HDMI` cycles [V as reports] S7.
- SmartThings can set the input source when the TV exposes that capability, with Samsung-namespaced variants (`samsungvd.mediaInputSource` with a map of sources) [V] S6. That path needs cloud and OAuth.

### 3.5 Apps

- Launch and close by app ID over REST; status per app ID over REST [V] S3. App IDs are numeric strings that differ per app and sometimes per region or year [U].
- `ed.installedApp.get` returns the list on some models only; Home Assistant states app lists come from "some older models" [V] S2.
- Deep links: `ed.apps.launch` accepts a `metaTag` [V] S3. What Netflix, YouTube, Hulu accept in it is undocumented [U].

### 3.6 Text entry

- `SendInputString` only reaches the system on-screen keyboard while it is open [U, consistent with S3's handling of IME start/end events]. Apps that draw their own keyboard ignore it [U].
- Samsung documents that pressing a key on a physical keyboard hides the on-screen keyboard [V] S12. Interaction between an attached HID keyboard and the WebSocket text path is unknown [U].

### 3.7 What can be read (state feedback)

| Signal | Source | Notes |
|---|---|---|
| Reachable / power state | REST device info; WebSocket connect | Field present on newer sets only [U] |
| Volume, mute | UPnP | Model dependent [V] S2 |
| Is app X in the foreground | REST status per app ID | One request per candidate app [U] |
| A text field is focused | WebSocket keyboard events | [U] exact events |
| Current input | SmartThings only | Not available locally over IP [U] |
| Menu focus, on-screen text | Nothing | Hard limit: the TV exposes no screen content |

### 3.8 Model-year variation

| Years | Platform | Local control | Notes |
|---|---|---|---|
| pre-2014 | Orsay | Port 55000 keys | Out of scope |
| 2014 (H), part of 2015 (J) | Orsay/early Tizen | Encrypted v1, PIN | Out of MVP scope [V] S2, S3 |
| 2016 (K) | Tizen | `ws://:8001`, no token | [V] port; [U] no-token |
| 2017 to 2023 | Tizen | `wss://:8002` with token | Mainstream target |
| 2024 to 2025 | Tizen / One UI Tizen | Mixed reports: a 2024 TV works over WebSocket (openHAB); a DU8300 thread reports `ms.channel.timeOut` | [V as reports] S8. Highest drift risk |

Samsung states the integrator protocol is stable across years except one port change in 2020 [V] S1. "Some codes are different on the 2016+ TVs" [V] S2.

### 3.9 Latency characteristics

- A persistent WebSocket avoids per-command handshakes. Expected LAN send time is tens of milliseconds [U].
- `samsungtvws` defaults to a 1 second delay between keys [V] S3. That is a conservative library default, not a measured TV limit. The real minimum reliable inter-key interval must be measured per model.
- App launch time (seconds) is TV-bound and outside our control.

### 3.10 Hard limits

1. No screen readback of any kind.
2. No discrete power-on over IP; WoL is model and network dependent.
3. No local read of the current input.
4. Text injection only into the system keyboard.
5. Undocumented API with no stability promise; behaviour drifts with firmware.

## 4. Required design elements

1. **TV driver interface with capability flags**, so each action routes to whichever channel the specific TV actually supports.
2. **Capability probe** at onboarding and after every firmware change: token flow, key echo, app list, app status, UPnP volume, power-state field, WoL from 1 minute / 1 hour / overnight standby.
3. **TV profile data** (not code): key map, timings, app catalog, quirks, keyed by model code and firmware.
4. **Connection manager**: one long-lived WebSocket, keepalive, backoff, detection of token rejection, automatic re-pair prompt in the app.
5. **Key pacer** with per-profile inter-key interval and a bounded queue.
6. **Power state machine** combining REST, WebSocket, UPnP and (from the hub) CEC evidence.
7. **App catalog** with curated IDs and aliases, probed against the TV by REST status.
8. **Text bridge** that watches keyboard-open events and falls back to the HID channel.
9. **Volume via UPnP** for absolute set and readback; key stepping otherwise.
10. **Optional SmartThings adapter** behind a feature flag (input source, picture and sound mode, cloud power-on).
11. **Address tracking**: store wired and wireless MAC, rediscover by SSDP/mDNS, recommend a DHCP reservation.
12. **Samsung TV simulator** for CI (WebSocket, REST, UPnP, token prompt, keyboard events).

## 5. First-degree consequences

- The network API alone covers keys, app launch, typing into system text fields, volume read and set (where UPnP exists), and power-off.
- It does not reliably cover power-on after one minute, discrete input selection, or text in apps with custom keyboards. These are exactly the cases the hub's CEC, HID and IR channels must justify themselves on.
- The user must change two or three TV settings once. Onboarding must walk through them with model-year specific menu paths.

## 6. Second-degree consequences

- **Compatibility:** every model year needs a probe result before claims are made. Support statements must be per capability, not per TV.
- **Security:** anyone on the LAN can attempt pairing; the TV's own prompt is the only gate. "First time only" trades prompts for a durable token that must be protected on the hub.
- **Conflict:** some Samsung control partners ask for **Anynet+ (HDMI-CEC) OFF** because it "can disrupt communication" [V] S1. Our plan wants CEC on. This must be measured, not assumed.
- **Performance:** per-app status polling to find the foreground app costs one request per candidate; poll only a short list and only after a launch.
- **Failure modes:** silent success (TV acks a key it ignores), token loss after TV reset, IP change, TV on guest VLAN, Eco settings altering standby behaviour [V] S1.
- **Support:** firmware updates can remove features without notice. A drift detector and a public compatibility table reduce support load.
- **Rollout:** start with the owner's TV, then recruit sets from at least 2019, 2021, 2023 and 2024+.

## 7. Open decisions

| ID | Decision | Options | Needed to decide |
|---|---|---|---|
| SAM-1 | Exact first target model and year | Unknown today | Owner reads Settings > Support > About This TV |
| SAM-2 | Use SmartThings cloud as an optional channel | Off; opt-in; required for inputs | Probe results for local input switching; owner's view on cloud dependence |
| SAM-3 | Anynet+ ON or OFF | ON (enables CEC) vs OFF (partner guidance) | Spike measurement of IP-control reliability with CEC on |
| SAM-4 | Access Notification setting recommended to users | "First time only" vs "Always" | Security review; reconnect behaviour |
| SAM-5 | Investigate the integrator IP Control protocol | Ignore; research; adopt | Whether it offers discrete input and power; licensing terms |
| SAM-6 | Support 2014 to 2016 sets | No; later | Demand |

## 8. Recommended tests and diagnostics

**Feasibility spike S1 (Samsung network characterization), on the owner's TV, no hub wiring needed:**

1. Record model code, year, firmware, wired and wireless MAC, connection type.
2. `GET http://<tv>:8001/api/v2/`; save the JSON. Note token support and power-state fields.
3. Pair over port 8002; confirm token reuse across reconnects with Access Notification in both settings.
4. Send each key in the draft key map; a human marks seen / not seen. Include `KEY_HDMI`, `KEY_HDMI1..4`, `KEY_SOURCE`, `KEY_MENU`, `KEY_TOOLS`.
5. Find the minimum reliable inter-key interval: 20 presses of `KEY_DOWN` in a long list at 300, 200, 150, 100, 75, 50 ms; count arrivals.
6. Request the installed-app list; then probe 20 curated app IDs by REST status.
7. Launch, detect foreground, and close 5 apps. Time launch to "visible".
8. Open a search field in 5 apps; test `SendInputString`; record which apps accept it and which events arrive.
9. UPnP: fetch `:9197/dmr`; get and set volume and mute; subscribe to events.
10. Power: with Power On With Mobile ON, test WoL after 30 s, 5 min, 1 h and overnight, wired and Wi-Fi, 10 trials each. Record success and time to picture.
11. Optional: SmartThings OAuth app; list the TV's capabilities; test input source and picture mode; time the round trip.
12. Optional: port-scan the owner's own TV with IP Remote on and off to see what the integrator protocol opens.

**Pass criteria to keep the network channel as primary:** token survives 20 reconnects; at least 95% key delivery at an interval of 150 ms or less; app launch by ID works for the owner's top 5 apps.

**Standing diagnostics:** a `probe` command that reruns steps 2 to 10 unattended where possible and writes a capability report; a firmware-change trigger for it; per-command success counters by channel.
