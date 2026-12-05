# Domain Audit: Samsung TV Control (`samsung_tv_control`)

- **Date:** 2026-12-04
- **Domain:** Samsung Tizen Smart TV control protocols, capabilities by model year, pairing, latency, state feedback, and interface limits
- **Status:** Feasibility & domain audit (greenfield; target TV model/year not yet known)

---

## 1. Scope

Evaluate every control and state-inspection channel available on Samsung Smart TVs running Tizen (2016–2026 model years) to determine:
1. What can be controlled directly vs. only via UI navigation or hardware fallback.
2. What state can be read reliably vs. what is write-only / opaque.
3. How year-to-year firmware drift, standby power policies, and app sandboxing affect reliability.
4. Where the physical hub (IR / HDMI-CEC / USB HID) is genuinely required vs. redundant with network control.

Out of scope: pre-2016 Orsay/Legacy TCP port `55000` Samsung TVs (documented only as non-target boundary), Samsung monitors, non-Samsung TVs (LG webOS, Sony/Google TV, Roku TV) beyond keeping our driver abstraction clean.

---

## 2. Sources Consulted

- **Home Assistant — Samsung Smart TV Integration** (`home-assistant.io/integrations/samsungtv`): REST probe on `8001`/`8002`, `TokenAuthSupport`, `samsungtvws` integration, subnet/VLAN restrictions, UPnP DMR volume.
- **`xchwarze/samsung-tv-ws-api` (`samsungtvws`)** (GitHub / PyPI): `SamsungTVWSAsyncRemote`, port `8002` `wss://` handshake, Base64 `name`, `token` persistence, `ms.remote.control`, `ed.apps.launch`, `ed.installedApp.get`, Art Mode handling.
- **Rust `samsung_tv` crate documentation (`docs.rs`)**: Port `8002` TLS enforcement on 2022–2024 Tizen models and token lifecycle.
- **Samsung Community Forums & SmartThings Developer Community** (`us.community.samsung.com`, `community.smartthings.com`):
  - Anynet+ (HDMI-CEC) deep-standby wake lockup after 30–60+ minutes on 2020–2025 Q-series and OLED (S95/Q95) models.
  - SmartThings Personal Access Token (PAT) 24-hour expiration enforcement (effective late 2024 onward) requiring OAuth 2.0 refresh flows for long-lived integrations.
  - Frame TV Art Mode vs. true power-off (`KEY_POWER` 3–4s press-and-release sequence; discrete `KEY_POWERON`/`KEY_POWEROFF` inconsistency).
  - Wake-on-LAN (WoL) failure on Wi-Fi and deep-sleep Ethernet NIC shutdown, plus spontaneous midnight self-wake quirks with IP remote standby enabled.
- **UPnP Forum `RenderingControl:1` & Samsung DMR implementations** (GitHub / Home Assistant / SmartThings LAN Edge drivers): TCP port `9197` `/upnp/control/RenderingControl1` SOAP `GetVolume`, `SetVolume`, `GetMute`, `SetMute`; deprecation of legacy `MainTVAgent2` SOAP on port `7676`.
- **Samsung Tizen USB HID & App Sandboxing field reports** (Samsung support docs, community benchmarks): USB HID keyboard/mouse working in Tizen Home/Browser/YouTube search vs. ignored/blocked in Netflix and Hulu Tizen apps; `SendInputString` restrictions inside third-party streaming containers.
- **RemoteCentral & IRDB Samsung IR protocol specifications**: `SAMSUNG32` (NECx2-family, 38 kHz carrier, 4.5 ms/4.5 ms leader, 560 µs mark / 1600 µs or 560 µs space).

---

## 3. Current State of the Art and Constraints

### 3.1 Interface Matrix (Samsung Tizen 2016–2026)

| Channel | Endpoint / Transport | Auth | Primary Capabilities | Read State? | Known Limits & Model-Year Drift |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **REST Device Info** | `http://<IP>:8001/api/v2/` or `https://<IP>:8002/api/v2/` | None (LAN) | Probe model, OS, `TokenAuthSupport`, `FrameTVSupport`, `PowerState` | Partial (`PowerState`: `"on"`/`"standby"`, model, MAC/Wi-Fi) | `PowerState` suffers from stale/false `"on"` briefly after sleep or in Frame Art Mode. Unreachable in deep standby. |
| **REST App API** | `http://<IP>:8001/api/v2/applications/{appId}` | None (LAN) | `GET` status, `POST` launch, `DELETE` close (older Tizen) | Yes (older models) | **Degraded/broken on many 2022–2025+ models** (QxxB/C/D/E): returns `404`/`500` or closed port `8001` for mutating calls. Do not depend on it as sole app launcher. |
| **WebSocket Remote** | `wss://<IP>:8002/api/v2/channels/samsung.remote.control?name=<b64>&token=<tok>` (legacy `ws://:8001`) | On-screen Allow prompt -> persistent `token` | Remote keys (`ms.remote.control`: `Click`, `Press`, `Release`), app launch (`ms.channel.emit` -> `ed.apps.launch`), app list (`ed.installedApp.get`), text (`SendInputString`), Frame Art channel (`com.samsung.art-app`) | Very limited (`ed.installedApp.get` when permitted; Art Mode channel on Frame TVs; **no screen/UI tree, no active app on many models, no current HDMI input**) | Same-subnet restriction (blocks cross-VLAN unless proxied). Self-signed TLS cert on `8002` (must disable CA verification or pin TV cert). `ed.installedApp.get` fails or returns empty on several 2022–2025 firmwares. `SendInputString` often ignored inside Netflix/Hulu/Cobalt custom keyboards. Accidental "Deny" blacklists client IP/name in TV Device Manager. |
| **UPnP DMR (`RenderingControl1`)** | SSDP discovery (`239.255.255.250:1900`) -> SOAP `POST http://<IP>:9197/upnp/control/RenderingControl1` (or dynamic SCPD URL) | None (LAN) | `GetVolume`, `SetVolume` (0–100), `GetMute`, `SetMute` | **Yes: exact volume & mute** (when TV is awake and using internal speakers or supported ARC sync) | Port can vary (`9197`, occasionally `7676` or dynamic); must discover via SSDP XML, never hardcode exclusively. When audio is routed to an external eARC/optical soundbar/AVR, `GetVolume`/`SetVolume` may be ignored or read 0 (`[UNVERIFIED]` across all eARC soundbars — test in spike). |
| **UPnP `MainTVAgent2`** | Port `7676` SOAP (`GetSourceList`, `GetCurrentExternalSource`, `SetMainTVSource`) | None | Source listing/switching on legacy models | Legacy only | **Deprecated / removed on 2022–2025+ Tizen firmware.** Treat only as optional opportunistic probe, never a core dependency. |
| **Wake-on-LAN (WoL)** | UDP broadcast/directed magic packet (port `7`/`9`, 6×`0xFF` + 16×MAC) | None | Wake from shallow network standby | Write-only | **Unreliable on Wi-Fi** (radio powers down). Even on **Ethernet**, Tizen cuts NIC power in deep standby on many models. Enabling IP remote/network standby can also trigger "ghost wake" bugs from router ARP/multicast sweeps. |
| **HDMI-CEC (Anynet+)** | Physical HDMI pin 13 (`cec-ctl` / `/dev/cec0`) | Physical cable | `Image View On` (`0x04`), `Standby` (`0x36`), `Set Stream Path` (`0x86`), `Give Device Power Status` (`0x8F`), `Report Power Status` (`0x90`), bus snooping (`Active Source`, `Routing Change`) | **Yes: power status & active HDMI physical address** (when CEC bus alive) | **Overnight deep-standby lockup bug** documented on 2020–2025 Q/OLED models (CEC works 5 min after off, ignored after 1–8 hours off). eARC soundbar CEC loops can fight active-source changes. Requires TV setting `Anynet+ (HDMI-CEC) = On`. |
| **USB HID (Keyboard / Mouse)** | TV USB-A port -> Hub USB-C gadget (`/dev/hidg0`, `/dev/hidg1`) | Physical cable | Native Tizen Home, Settings, Browser, YouTube search typing; directional arrows, Enter, Esc | Write-only (no focus or IME state readback) | **Severely inconsistent across streaming apps:** Netflix and Hulu Tizen apps largely ignore USB HID keyboards and block mouse cursors. TV USB ports often lose 5V in standby (disrupting enumeration/re-enumeration on wake). |
| **Infrared (IR)** | 38 kHz IR LED (`SAMSUNG32` protocol) | Line of sight (emitter placed at TV IR sensor) | `KEY_POWER` (toggle), discrete `POWER_ON` / `POWER_OFF` (model-dependent), `VOL+/-`, `MUTE`, `HDMI1-4` (model-dependent), full D-pad | Write-only | **Only 100% reliable wake channel from cold/deep standby** because TV IR receiver stays powered (<0.5 W). Discrete `POWER_ON`/`POWER_OFF` IR codes sometimes behave as toggles on Frame TVs (requiring 3–4 s hold for full off). Requires careful emitter placement (subtle IR blaster stick-on or bounce). |
| **SmartThings Cloud API** | `https://api.smartthings.com/v1/devices/{id}/commands` | OAuth 2.0 (PATs expire every **24 hours**!) | Cloud power-on (some models), input switching (`mediaInputSource`), volume, app launch, exact current input/app status on some models | Yes (highest state visibility on 2022–2025 TVs, cloud-lagged) | **High latency (500–2000+ ms)**, internet/cloud dependency, **24-hour PAT expiration** kills simple personal-token setups unless full OAuth 2.0 app registration + token refresh is built. Useful only as **optional opt-in adapter**, never required for core local control. |

### 3.2 Critical Gaps & Challenges to the Brief's Initial Assumptions

1. **Challenge #1 — IR cannot be "last resort" for Power-On:**
   The brief proposes channel priority `Network -> HDMI-CEC -> USB HID -> IR (last resort)`. Evidence across 2020–2025 Samsung Tizen models shows that **both WoL and HDMI-CEC fail after extended deep standby**, whereas **IR wakes the TV unconditionally**. Recommendation: keep `Network -> CEC -> HID -> IR` for **awake operations**, but invert power-on from deep standby to a **staged state-verified wake ladder**:
   - Step A: Probe `GET :8001/api/v2/` + CEC `Give Device Power Status` (fast 150 ms check; if already `"on"`, no-op — avoids accidental toggle-off!).
   - Step B: Send **WoL + CEC `Image View On`** simultaneously (fast, silent, handles shallow standby without risk of IR toggle ambiguity). Wait up to `1.5 s` for network/CEC alive signal.
   - Step C: If still unreachable/standby, fire **IR `POWER_ON` discrete code** (if verified supported during TV calibration) or **IR `KEY_POWER` toggle** (ONLY because Step A+B confirmed TV is off!), then poll until network API responds.
2. **Challenge #2 — USB HID will NOT reliably type into Netflix/Hulu:**
   Streaming apps on Tizen run sandboxed Leanback UIs (Cobalt/WebKit/custom) that routinely drop USB HID keyboard/mouse events AND ignore WebSocket `SendInputString`. Therefore, **typing into arbitrary apps requires a capability-aware fallback chain**:
   - (1) WS `SendInputString` (works best when Tizen native IME is open)
   - (2) USB HID keyboard (verified per-app during spike: works in Browser/Tizen Search/YouTube)
   - (3) Deterministic virtual-keyboard D-pad navigation (slow, only if explicitly requested or calibrated) or deep-link/search launch where available (e.g., YouTube/DIAL or `ed.apps.launch` with `metaTag` where supported — `[UNVERIFIED]` per app/year; must test in spike).
3. **Challenge #3 — App-ID Drift & Regional Variation:**
   Tizen app IDs vary by year and region (e.g., YouTube `111299001912`, Netflix `3201907018807`, Prime Video `3201910019365`, Hulu `3201601007625`, Apple TV `3201807016597`, Disney+ `MCmYXNxgcu.DisneyPlus` or numeric variants). Because `ed.installedApp.get` fails on some 2022–2025 firmwares, the hub cannot rely solely on dynamic app discovery; it needs a **curated seed catalog + dynamic `ed.installedApp.get` merge + user-editable alias/app-ID overrides + REST/WS dual-probe validation**.

---

## 4. Required Design Elements

1. **Capability-Probing TV Driver (`SamsungTizenDriver`)**:
   - On onboarding, execute an automated **Discovery & Capability Probe** against the target TV:
     - `GET http://<IP>:8001/api/v2/` & `https://<IP>:8002/api/v2/` -> extract `model`, `modelName`, `OS`, `version`, `TokenAuthSupport`, `FrameTVSupport`, `wifiMac`.
     - SSDP M-SEARCH -> discover UPnP `RenderingControl:1` URL (port `9197` or dynamic) and test `GetVolume`/`GetMute`.
     - Pair on `wss://<IP>:8002/api/v2/channels/samsung.remote.control?name=<base64>` (fallback `8001` only if `TokenAuthSupport == "false"`). Persist `token` securely.
     - Probe `ed.installedApp.get` and record whether dynamic app enumeration works.
     - Test discrete `KEY_HDMI1`..`KEY_HDMI4` and IR discrete `POWER_ON`/`POWER_OFF` during guided setup wizard; store results in a **Device Capability Profile** (`tv_profile.json`).
2. **Persistent WebSocket Connection Manager**:
   - Maintain **one** long-lived `wss://:8002` connection from the Hub to the TV (not a fresh TLS handshake per keypress, which adds 150–400 ms and risks re-triggering pairing popups or hitting Tizen's low concurrent-socket limit).
   - Implement exponential backoff reconnect, keepalive ping/pong, clean `Release` on any `Press` command (with a mandatory server-side watchdog timeout so a crashed client never leaves `KEY_POWER` or `KEY_VOLUP` held down!).
3. **Frame TV / Art Mode State Machine**:
   - If `FrameTVSupport == "true"`, distinguish three power states: `off` (deep standby), `art_mode`, and `on` (active viewing). Expose explicit intent handling for "turn off completely" (`KEY_POWER` hold 3.5 s) vs. "art mode / screen off" (short tap).
4. **Canonical State Cache & Confidence Model**:
   - Because Samsung TVs lack a complete local state API, maintain an inferred + observed state model on the Hub with **source and confidence metadata**:
     - `power`: `on | standby | art_mode | unknown` (from REST + CEC `Report Power Status`)
     - `volume`: `0..100 | null` + `muted: bool | null` (from UPnP `RenderingControl1`; marked `external_audio` if soundbar intercepts)
     - `active_input`: observed from CEC `Active Source` / `Routing Change` + last commanded input
     - `active_app`: last commanded app (timestamped, low confidence after manual remote use unless confirmed via REST/SmartThings)
5. **Blind Menu Navigation Profile Store**:
   - Store versioned **Tizen Year Profiles** (e.g., Tizen 6.0 / 2021, Tizen 6.5 / 2022, Tizen 7.0 / 2023, Tizen 8.0 / 2024+) with anchor resets (`KEY_EXIT` -> `KEY_SETTINGS` / `KEY_MENU`) plus user-recorded **"Teach Once" Macros** with per-step delays.

---

## 5. First-Degree Consequences

- **Unified Control Semantics:** Higher layers (AI Brain & iOS UI) call high-level normalized actions (`power(on)`, `set_volume(20)`, `launch_app("netflix")`, `switch_input("hdmi2")`) without knowing whether port `8002`, UPnP `9197`, CEC, or IR fulfilled the action.
- **Zero Per-Phone Pairing Popups:** Because the Hub holds the single Samsung `token` on the LAN, adding a second family iPhone does NOT trigger Samsung's on-screen "Allow/Deny" prompt or risk an accidental "Deny" blacklist.
- **Fast Awake Latency:** Persistent `wss://:8002` + UPnP `9197` execute individual remote commands in **25–80 ms** over LAN once connected.

---

## 6. Second-Degree Consequences

- **Compatibility:** Unknown target TV model/year means the onboarding capability probe is non-optional; hardcoding 2019 REST endpoints or assuming `ed.installedApp.get` works will silently fail on 2022–2025 TVs. External eARC soundbars/AVRs can break UPnP volume control (requiring CEC Audio System control `0x44` / IR soundbar fallback — must be flagged in setup).
- **Security:** Samsung's port `8002` uses a self-signed certificate without a standard public CA chain; naive TLS verification fails, while blind `InsecureSkipVerify` enables LAN MITM. Mitigation: pin the TV's observed self-signed cert fingerprint during initial pairing (TOFU) and bind to the TV's MAC/UUID. Samsung pairing tokens grant full remote control over LAN and must be stored encrypted (`0600`).
- **Performance:** Tizen's WebSocket server drops or rate-limits rapid bursts of keystrokes (sending keys faster than ~80–120 ms apart causes missed D-pad steps during blind macros!). Therefore, macros need a configurable **key pacing queue** (default 120 ms for list navigation, 350–500 ms for menu transitions).
- **Failure Modes:**
  - *Accidental "Deny" on TV prompt:* Blacklists Hub IP/MAC in TV settings (`Settings > General > External Device Manager > Device Connection Manager > Device List`). Recovery requires clear UX instructions telling the user how to un-block on the TV.
  - *DHCP IP change:* TV IP changes after router reboot -> breaks static IP config. Mitigation: resolve by TV `uuid`/`MAC` via SSDP/mDNS re-discovery on connection failure (and recommend router DHCP reservation).
  - *Toggle-Power Desync:* Firing IR `KEY_POWER` toggle when the TV is actually on (e.g., network API momentarily timed out) turns the TV *off* instead of *on*. Mitigation: cross-check **both** REST `:8001` and CEC `pow 0` before ever falling back to a toggle IR code; prefer discrete IR `POWER_ON` whenever supported.
  - *Midnight Ghost-Wake:* If TV "IP Remote" causes spontaneous wakes, users may disable IP Remote in TV settings — our Hub must detect unreachable standby cleanly and fall back to CEC/IR wake without requiring IP Remote to stay on.
- **Support:** Firmware updates pushed silently by Samsung can alter Tizen menu structures (breaking built-in blind macros) or deprecate `ed.apps.launch` syntax. Diagnostics must capture exact `modelName`, `version`, and failed WS response payloads so profiles can be patched quickly.
- **Rollout:** Ship a **TV Compatibility Matrix & Capability Report** generated automatically by the Hub's probe tool so new TV models (or future LG/Sony drivers) follow a deterministic onboarding checklist instead of guesswork.

---

## 7. Open Decisions

1. **Target Samsung TV exact model, year, and firmware version:** Must be recorded before finalizing default app IDs, Frame TV handling, discrete IR support, and Tizen menu maps.
2. **Audio output topology (TV speakers vs. eARC/optical soundbar/AVR):** Determines whether UPnP `9197` `SetVolume` works or whether volume must route through CEC System Audio Control / TV `KEY_VOLUP`/`KEY_VOLDOWN` / soundbar IR.
3. **Optional SmartThings Cloud Adapter:** Whether to invest in an OAuth 2.0 SmartThings integration (since 24h PATs are unusable long-term) for richer `active_input` / `active_app` state feedback, OR keep the system **100% local-only** (no Samsung cloud account required).
4. **Network connection of the TV (Ethernet vs. Wi-Fi):** Ethernet improves shallow-standby WoL reliability and eliminates Wi-Fi jitter; confirm whether the TV has wired Ethernet available.

---

## 8. Recommended Tests and Diagnostics (Including Hardware Feasibility Spike)

### Day-1 Feasibility Spike (Run on Owner's Actual Samsung TV — Target: 2 Hours)
Before writing production driver code, run a read-only/manual diagnostic checklist against the target Samsung TV (once implementation begins):
1. **Probe & Inventory:** `curl http://<TV_IP>:8001/api/v2/` and `curl -k https://<TV_IP>:8002/api/v2/`; log `modelName`, `OS`, `version`, `TokenAuthSupport`, `FrameTVSupport`, `PowerState`.
2. **WS Pairing & Latency:** Connect to `wss://<TV_IP>:8002/api/v2/channels/samsung.remote.control`, approve once, measure round-trip latency of 20 `KEY_VOLUP`/`KEY_VOLDOWN`/`KEY_DOWN` clicks, and verify token reuse across reconnects.
3. **App Enumeration & Launch:** Test `ed.installedApp.get`, `ed.apps.launch` (Netflix, YouTube, Hulu), and `GET/POST :8001/api/v2/applications/{id}`. Record which paths work.
4. **Volume Read/Write:** Discover UPnP DMR via SSDP, test `GetVolume`, `SetVolume`, `GetMute`, `SetMute` on port `9197` (both with TV speakers and any attached soundbar).
5. **Cold/Deep-Standby Power-On Matrix (Critical!):** Turn TV off and wait **> 2 hours (and overnight)**, then test independently:
   - Ethernet/Wi-Fi WoL magic packet
   - HDMI-CEC `Image View On`
   - IR discrete `POWER_ON` (`SAMSUNG32`) vs. IR `KEY_POWER` toggle
   Record success/failure for each after 5 min, 1 hr, and 8 hr standby.
6. **Text Input Matrix:** Open search bars in (a) Tizen Home, (b) YouTube, (c) Netflix, (d) Hulu. Test both WS `SendInputString` and a physical USB keyboard plugged into the TV. Record a pass/fail table per app.
7. **Discrete Input Matrix:** Test WS `KEY_HDMI1`..`KEY_HDMI4`, CEC `Set Stream Path`, and discrete IR HDMI codes.

### Automated Diagnostics Built into the Hub
- `remotetv-diag tv-probe`: Generates a sanitized JSON capability report (redacting token/IPs on export).
- Continuous health metrics: WS reconnect count, command RTT p50/p95, wake-channel escalation histogram (how often WoL vs. CEC vs. IR was needed), UPnP poll error rate.
