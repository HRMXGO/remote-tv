# Domain Audit: Hub & Connector Hardware (`hub_hardware`)

- **Date:** 2026-12-04
- **Domain:** Raspberry Pi 4 prototype hardware (with Pi 5 dev compatibility), USB-C gadget mode, HDMI-CEC, IR blaster, power/thermal/SD reliability, ESP32-S3 long-term path, and Hardware-vs-App-Only justification
- **Status:** Feasibility & domain audit (no hardware touched yet)

---

## 1. Scope

Audit the physical Hub/Executor hardware architecture across three horizons:
1. **Prototype target:** Raspberry Pi 4 Model B (owner also has a Pi 5 — design must run cleanly on Pi 4 and document Pi 5 deltas so dev work on Pi 5 does not hide Pi 4 pitfalls or vice versa).
2. **Long-term minimalist hardware target:** ESP32-S3-class dongle (low BOM, instant boot, single-purpose I/O executor).
3. **Zero-hardware baseline challenge:** Rigorously evaluate whether dedicated hardware truly earns its place over an iOS app-only (or LAN-server-only) deployment.

---

## 2. Sources Consulted

- **PiKVM Hardware & USB Gadget Documentation** (`docs.pikvm.org`, PiShop USB-C Splitter docs): Pi 4 single USB-C OTG port (`dwc2` + `libcomposite` `configfs`), `/dev/hidg0` & `/dev/hidg1`, 5V VBUS backpowering hazards, power/data Y-splitter isolation (severing host VBUS while preserving D+/D-/GND).
- **Linux Kernel V4L2 CEC & `v4l-utils` Documentation** (`cec-ctl`, Raspberry Pi Forums, `vc4-drm` kernel driver): `/dev/cec0` vs `/dev/cec1` on Pi 4 vs Pi 5, `HDMI0` primary CEC mapping, `libcec`/`cec-client` initialization bugs (`f.f.f.f`) on Pi 5 vs kernel-native `cec-ctl`, `hdmi_ignore_cec_init=1` boot parameter to prevent TV auto-switch on Pi reboot.
- **Raspberry Pi 4 & Pi 5 Power & GPIO IR Docs** (`raspberrypi.com`, `gordonturner.com`, `digikey.com`): `dtoverlay=gpio-ir-tx,gpio_pin=24`, `/dev/lirc0`, `ir-ctl -S samsung:...`, transistor driver requirement (2N2222 / MOSFET + current-limiting resistor), Pi 5 5V/5A USB-PD negotiation conflicts in gadget mode.
- **Espressif ESP-IDF & ESP32-S3 Documentation** (`docs.espressif.com`, ESPHome CEC projects, `esp32-rmt-ir`): ESP32-S3 native USB-OTG (GPIO 19 `D-`, GPIO 20 `D+`, TinyUSB composite HID), hardware RMT peripheral for jitter-free 38 kHz `SAMSUNG32` IR TX/RX, open-drain GPIO (`GPIO_MODE_INPUT_OUTPUT_OD`) bit-banged HDMI-CEC with protection diode/MOSFET.
- **Raspberry Pi OS Embedded Hardening Docs** (`raspberrypi.com`, Rugix, RAUC, Mender): `overlayfs` read-only root, BCM2835 hardware watchdog (`dtparam=watchdog=on`), `tryboot` A/B updates.

---

## 3. Current State of the Art and Constraints

### 3.1 Does Hardware Truly Earn Its Place vs. App-Only? (Explicit Evaluation)

| Capability | iPhone App-Only (Direct LAN) | App + Headless Server (No TV Cables) | App + Pi 4 / ESP32-S3 Hub (Cabled to TV) |
| :--- | :--- | :--- | :--- |
| Awake remote keys, volume, mute, app launch | **Yes** (`wss://:8002` + UPnP `9197`) | **Yes** | **Yes** |
| Reliable wake from overnight deep standby | **No** (Wi-Fi/deep-sleep WoL fails) | **No** (same WoL limit) | **Yes (via IR blaster + CEC)** |
| Physical HDMI bus state / active source snooping | **No** | **No** | **Yes (via HDMI-CEC)** |
| USB HID keyboard/mouse in Tizen Home/Browser/YouTube | **No** | **No** | **Yes (via USB OTG gadget)** |
| Zero per-phone Samsung pairing popups & shared macro DB | **No** (each phone pairs separately & manages own state) | **Yes** | **Yes** |
| Control soundbar/legacy IR peripherals | **No** | **No** | **Yes (via IR blaster)** |
| BOM / Cable / Setup Complexity | **$0, 0 cables** | **$0 incremental (uses existing Linux/DGX box)** | **~$60–95 (Pi 4 prototype) / ~$12–20 (ESP32-S3); 2–3 cables behind TV** |

**Verdict (Evidence-Based Position):**
- **Hardware DOES earn its place, but ONLY for a narrow, concrete set of physical I/O problems:** (1) **100% reliable wake from cold/deep standby via IR**, (2) **HDMI-CEC power/input state & switching**, and (3) **USB HID where verified useful** (plus optional IR control of non-network soundbars).
- **Hardware does NOT earn its place for AI orchestration or general network remote control.** Putting a bulky Pi 4 with a fragile USB-C power/data splitter behind a TV *just* to proxy WebSocket packets would be over-engineered.
- **Architectural Consequence:** Split **Brain** (AI + state + macro orchestration + Samsung Network Driver) from **Executor** (dumb physical I/O daemon exposing IR, CEC, and optional HID). This unlocks three deployment modes with the **exact same iOS app and API**:
  1. **Hub-Free / Network-Only Mode (Zero hardware):** Brain runs on existing Linux server (or embedded in iOS for local demo); ~75% of functionality works immediately with zero cables behind the TV (limited only on deep-standby wake, CEC, and HID).
  2. **Pi 4 Prototype Hub (Full I/O):** Brain + Executor co-located on Pi 4 (or Brain on Linux server, thin Executor on Pi 4).
  3. **ESP32-S3 Dongle (Minimalist Endgame):** Brain runs on Linux server / iPhone / Cloud; tiny $15 ESP32-S3 behind TV runs **only** the stateless Executor (IR RMT + USB HID + optional CEC) over Wi-Fi/mTLS!

### 3.2 Raspberry Pi 4 Hardware Specifics & Constraints

1. **USB-C Gadget Mode (`dwc2` + `configfs`) — The Backpowering Trap:**
   - Only the Pi 4's single **USB-C port** supports USB peripheral/OTG mode; the four USB-A ports are host-only via the VL805 PCIe controller.
   - Plugging that USB-C port directly into a Samsung TV USB-A port fails because: (a) TV USB ports typically supply only **0.5 A–1.0 A** (far below Pi 4's **5V / 3A** requirement, causing brownouts/SD corruption), (b) TV USB ports often **cut 5V power in standby** (killing the Pi right when you need it to wake the TV!), and (c) externally powering the Pi simultaneously without VBUS isolation causes **backpowering** between the wall PSU and the TV's USB motherboard rail.
   - **Mandatory Hardware Mitigation:** Use a purpose-built **VBUS-isolated USB-C Power/Data Splitter** (e.g., PiKVM USB-C splitter or equivalent PCB where the TV-side USB-A cable carries ONLY `D+`, `D-`, and `GND`, with `5V VBUS` physically severed/blocked, while an independent official 5V/3A wall PSU feeds the Pi's power input).
   - **Kernel Configuration:** `/boot/firmware/config.txt` -> `dtoverlay=dwc2,dr_mode=peripheral`; load `libcomposite`; provision composite HID keyboard (`/dev/hidg0`, 8-byte boot-protocol descriptor) + relative mouse (`/dev/hidg1`, 4-byte descriptor) via a systemd oneshot before the executor starts.
   - **Standby Re-Enumeration Quirk:** When the Samsung TV goes into deep standby and cuts USB host controller power, writes to `/dev/hidg0` block or return `EAGAIN`/`ESHUTDOWN`! The HID executor MUST open `/dev/hidg*` non-blocking with a strict write timeout (e.g., 100 ms), monitor UDC state (`/sys/class/udc/*/state` == `configured`), and never hang the daemon when the TV is off.

2. **HDMI-CEC on Micro-HDMI 0:**
   - Connect a micro-HDMI-to-HDMI cable from **Pi 4 `HDMI0`** (the port closest to USB-C) to an open HDMI port on the Samsung TV.
   - **CRITICAL Boot Config:** Add `hdmi_ignore_cec_init=1` in `/boot/firmware/config.txt` (and do NOT send `Active Source` on startup) so rebooting the Pi does NOT wake the TV or hijack the screen to a blank Linux console!
   - **Use Linux Kernel V4L2 CEC (`/dev/cec0` via `ioctl` / `cec-ctl` / Python/Rust wrapper), NOT legacy `libcec`:** `libcec` has well-documented regressions on Pi 5 (`f.f.f.f` physical address failures) and wraps legacy firmware IPC; Linux kernel `cec` subsystem (`v4l-utils` `cec-ctl` / direct `/dev/cec0` V4L2 API) works cleanly on **both Pi 4 and Pi 5** and exposes exact CEC frames, physical address discovery, and non-blocking event polling.
   - **Note on HDMI Output Signal:** Headless Pi 4 with KMS (`vc4-kms-v3d`) keeps `/dev/cec0` functional when an HDMI cable is connected, though EDID/HPD behavior when the TV is in deep standby must be verified in the hardware spike (`[UNVERIFIED]` whether Samsung drops HPD/5V in deep standby and disables `/dev/cec0` physical address until wake — if so, `cec-ctl` must re-configure logical address automatically on `CEC_EVENT_STATE_CHANGE`).

3. **IR Transmitter (and Optional IR Receiver for Learning):**
   - Use Linux kernel **`gpio-ir-tx`** (`dtoverlay=gpio-ir-tx,gpio_pin=24`, exposing `/dev/lirc0`) driven by `ir-ctl` or direct `/dev/lirc0` `LIRC_MODE_PULSE` writes (NOT deprecated `lircd` daemon).
   - **Electrical Circuit:** Never drive an IR LED straight from a 3.3V Pi GPIO (max ~16 mA -> < 0.5 m range). Use an NPN transistor (2N2222 / BC547) or N-channel MOSFET (2N7000 / IRLZ44N) switching a 940 nm IR LED (e.g., TSAL6200) from the 5V rail with a current-limiting resistor (~33–47 Ω for pulsed ~80–100 mA), or an off-the-shelf 3.5 mm stick-on IR emitter driven via a simple transistor module taped cleanly near the TV's IR sensor window.
   - Optional: add a 38 kHz IR receiver diode (TSOP38238) on a second GPIO (`dtoverlay=gpio-ir,gpio_pin=23`) strictly for prototype lab capture of exact owner-remote codes (unneeded in daily operation).

4. **Pi 4 vs. Pi 5 Development Deltas (Owner Has a Pi 5, Design Must Work on Pi 4):**

| Subsystem | Raspberry Pi 4 (Target) | Raspberry Pi 5 (Owner's Existing Dev Board) | Portability Rule |
| :--- | :--- | :--- | :--- |
| **USB-C Power + Gadget Mode** | 5V/3A (no strict 5A PD requirement); standard PiKVM splitter works cleanly | Strictly negotiates **5V/5A USB-PD**; standard passive splitters trigger low-voltage throttling unless GPIO 5V powered or PD-aware splitter used | Never assume Pi 5 PD negotiation; prototype HID with Pi 4 + VBUS-isolated splitter, OR test HID in Phase 1B on Pi 4 while developing Network+CEC+IR on Pi 5 |
| **HDMI-CEC Devices** | `/dev/cec0` on `HDMI0` | Exposes `/dev/cec0` (`HDMI0`) and `/dev/cec1` (`HDMI1`) via `vc4-drm` | Make CEC device path configurable (`CEC_DEVICE=/dev/cec0`) and target V4L2 `/dev/cec*` directly, never `libcec` |
| **GPIO / IR (`gpio-ir-tx`)** | Broadcom BCM2711 GPIO | RP1 southbridge GPIO (`gpio-ir-tx` overlay supported on recent Pi OS kernels, verify timing) | Abstract IR behind kernel `/dev/lirc0` (`LIRC_MODE_PULSE`), never raw `/dev/gpiomem` bit-banging |
| **Boot Config Path** | `/boot/firmware/config.txt` (Bookworm+) | `/boot/firmware/config.txt` | Target Raspberry Pi OS Lite 64-bit (Bookworm/Trixie) uniformly |

### 3.3 Path to Minimalist Hardware (ESP32-S3-Class Dongle)

| Feature | Pi 4 Executor | ESP32-S3 Dongle Executor (~$12–20 BOM) | Migration Constraint / Gap |
| :--- | :--- | :--- | :--- |
| **USB HID Keyboard/Mouse** | Linux `dwc2` + `configfs` (`/dev/hidg0,1`) | **Native USB OTG (GPIO 19/20) + TinyUSB** — *actually cleaner than Pi 4!* | **Power trap still exists!** If powered from TV USB port, TV standby cuts power -> dongle dies and cannot wake TV! Must use external 5V wall supply (USB-C PD/power input + VBUS-isolated TV USB pigtail, or dedicated always-on USB port if TV has one). |
| **IR Blaster (38 kHz)** | `gpio-ir-tx` `/dev/lirc0` | **Hardware RMT peripheral** (0% CPU jitter, native `SAMSUNG32` pulse train) — *superior to Pi 4!* | Needs external 940 nm IR emitter pigtail (dongle sits behind TV, IR sensor is on front bottom bezel). |
| **HDMI-CEC** | Native Linux V4L2 `/dev/cec0` via micro-HDMI 0 | Open-drain GPIO (`GPIO_MODE_INPUT_OUTPUT_OD`) + FET/diode level-shifter + HDMI plug/tap | **Hardest gap on ESP32-S3:** No native HDMI video/EDID controller. Software bit-banged CEC state machine (e.g., ESPHome `hdmi_cec` pattern) works on many TVs, but some Samsung TVs ignore CEC frames from an HDMI port with no HPD/5V/physical-address handshake (`[UNVERIFIED]` on 2022–2025 Samsung TVs — requires dedicated ESP32 spike later). |
| **Network & Crypto** | Wi-Fi/Ethernet + Linux TLS | Wi-Fi 2.4 GHz + BLE (for effortless iOS provisioning!) + mbedTLS (TLS 1.3 + Ed25519) | **Cannot run heavy Python/LLM orchestration.** Confirms why **Brain MUST be split from Executor** from Day 1! |
| **Boot Time & Reliability** | 15–30 s boot; SD card wear (needs `overlayfs` + watchdog) | **< 1.5 s boot; flash-only (no SD corruption); hardware WDT** | Massive reliability upgrade over Pi 4 for a "plug behind TV and forget" appliance. |

---

## 4. Required Design Elements

1. **Hard Brain / Executor Boundary (`ExecutorRPC` over Local Transport):**
   - Define a tiny, binary- or JSON-over-WebSocket/HTTP **Executor Protocol** with strictly primitive hardware verbs:
     - `ir.send(protocol, code, repeat_ms)`
     - `cec.send(opcode, dest, params)` / `cec.query_power()` / `cec.events` (async stream)
     - `hid.key_tap(usage_id, modifiers)` / `hid.type_ascii(text)` / `hid.mouse_move(dx, dy, buttons)`
     - `net.wol(mac)` (optional)
     - `health.ping()` -> returns attached capabilities (`["cec", "ir", "hid"]`), UDC state, CEC physical address, uptime, temperature.
   - Because this interface fits comfortably inside **< 150 KB of C/Rust firmware on an ESP32-S3** AND runs as a lightweight Rust/Go/Python daemon on Pi 4, migrating from Pi 4 to ESP32-S3 requires **zero changes to the iOS app or AI Brain**.
2. **Modular Hardware Enablement (Graceful Degradation):**
   - Every hardware subsystem (`cec`, `ir`, `hid`) is independently probed at startup and advertised in `capabilities`. Missing cable or disabled subsystem degrades gracefully without crashing the hub (e.g., if USB HID is unplugged or TV is off, `hid` reports `unavailable` while `ir` and `cec` stay online).
3. **Thermal, Power & Storage Resilience on Pi 4:**
   - Dedicated wall PSU (official 5V/3A on Pi 4).
   - Read-only root via `overlayfs` + dedicated persistent ext4 data partition (`/var/lib/remotetv`) so pulling the TV power strip never corrupts the OS.
   - BCM2835 hardware watchdog (`dtparam=watchdog=on`, systemd `RuntimeWatchdogSec=15s`).
   - Passive aluminum heatsink case (TV backs run 35–45 °C warm; avoid enclosed unvented plastic cases behind hot OLED/QLED panels).

---

## 5. First-Degree Consequences

- Splitting Brain and Executor guarantees the Pi 4 prototype never accumulates Linux-only architectural assumptions (like running a heavy Python AI stack tightly coupled to `/dev/hidg0`) that would block an ESP32-S3 endgame.
- Putting IR on an external small adhesive emitter pigtail guarantees reliable line-of-sight to the TV's front bezel IR receiver even when the Pi 4 (or future ESP32-S3) is velcro-mounted behind the TV.
- Making USB HID optional/capability-gated eliminates the Pi 4 USB-C splitter as a Day-1 blocker while still supporting full HID once validated.

---

## 6. Second-Degree Consequences

- **Compatibility:** Pi 5's 5V/5A USB-PD requirement means developing USB HID gadget mode on the owner's Pi 5 behaves differently from Pi 4; testing HID specifically on Pi 4 with a VBUS-isolated splitter is mandatory before signing off. On ESP32-S3, 2.4 GHz-only Wi-Fi means 5 GHz-only SSIDs won't work (requires 2.4 GHz or dual-band home Wi-Fi).
- **Security:** A USB HID gadget plugged into a TV (or any host) is a physical keyboard injection interface ("BadUSB"-equivalent capability). The Executor MUST NOT accept unauthenticated network commands — even on LAN, Brain↔Executor requires authenticated TLS/mTLS or Unix domain socket (`0600`) when co-located.
- **Performance:** Kernel `/dev/cec0` frames take ~100–250 ms (CEC runs at a slow ~400 bits/sec bus speed!). IR `SAMSUNG32` frame takes ~68 ms (+ repeat gap). USB HID keypress takes < 5 ms. Therefore, **never route high-frequency D-pad scrolling over HDMI-CEC** — keep D-pad on Network WS (or HID), reserve CEC for power/input/state!
- **Failure Modes:**
  - *USB-C backpowering or splitter failure:* Causes Pi brownouts, reboot loops, or TV USB port over-current warnings. Mitigation: verify zero continuity on VBUS between TV USB-A plug and Pi USB-C plug with a multimeter before first plug-in!
  - *`/dev/hidg0` blocking write when TV sleeps:* Freezes single-threaded executors. Mitigation: non-blocking I/O + UDC state check + per-write 100 ms timeout.
  - *Pi reboot hijacking TV HDMI input:* Annoying UX if `hdmi_ignore_cec_init=1` is omitted. Mitigation: mandatory boot config verification in startup self-test.
  - *IR emitter knocked loose behind TV:* Silent power-on failures. Mitigation: wake verification loop alerts iOS app ("IR wake did not bring TV online — check IR emitter placement").
- **Support:** Behind-the-TV hardware is physically hard to reach for debugging. Require a small **LED status pattern** (or Pi ACT/PWR LED pattern) + mDNS diagnostic health page / SSH-optional diagnostic bundle so users never have to un-mount the TV to troubleshoot.
- **Rollout:** Phased hardware rollout:
  - *Stage 0 (Zero Hardware):* Validate Network + AI + iOS end-to-end.
  - *Stage 1 (Pi 4/5 Network + CEC + IR):* Proves reliable deep-standby wake + CEC state with zero USB-C splitter complexity!
  - *Stage 2 (Pi 4 + VBUS-Isolated USB-C Splitter HID):* Add USB HID only after Day-1 TV keyboard spike confirms real value.
  - *Stage 3 (ESP32-S3 Executor Dongle):* Shrink Executor to $15 hardware once protocol stabilizes.

---

## 7. Open Decisions

1. **Pi 4 vs. Pi 5 for Prototype Phase 1:** Owner currently owns a Pi 5, brief requires compatibility with Pi 4. Decision: acquire a Pi 4 + PiKVM-style VBUS-isolated USB-C splitter for Phase 1B HID testing, or defer HID until Pi 4 arrives while doing Phase 1A (Network + CEC + IR) on Pi 5?
2. **Where does the Brain live long-term when Executor shrinks to ESP32-S3?** Options: (A) On the owner's always-on Linux server / DGX Spark, (B) Inside the iOS app itself (with ESP32-S3 as a pure LAN accessory — zero home server required!), or (C) Optional cloud relay. *(Preserving clean Brain/Executor split supports A and B seamlessly.)*
3. **USB HID Inclusion:** Keep USB HID as Phase 2 (contingent on Samsung TV app keyboard spike) vs. mandatory in MVP?
4. **ESP32-S3 HDMI-CEC vs. IR+HID-Only Dongle:** If Samsung TVs reject bit-banged CEC without HDMI video/EDID on ESP32-S3, is an **IR + USB-HID + Wi-Fi/BLE** ESP32-S3 dongle (relying on Network WS for everything awake and IR for 100% reliable wake) acceptable without an HDMI cable?
5. **IR Emitter Mechanical Design:** Adhesive micro-emitter cable routed to front bezel sensor vs. bounced high-power IR LED placed on media console facing the TV.

---

## 8. Recommended Tests and Diagnostics (Including Hardware Feasibility Spike)

### Hardware Feasibility Spike (Target: 3–4 Hours Before Committing to Hub BOM)
1. **Multimeter VBUS Safety Test (Mandatory before connecting Pi 4 to TV):** Verify open circuit (> 1 MΩ) between TV-side USB-A pin 1 (+5V) and Pi-side USB-C VBUS on the power/data splitter; verify continuity on D+, D-, GND.
2. **Pi 4 USB HID Gadget Spike:** Configure `dwc2` + `configfs` (`/dev/hidg0`, `/dev/hidg1`), plug into Samsung TV via VBUS-isolated splitter, verify TV detects "USB Keyboard" toast, send ASCII text in Tizen Home/YouTube/Netflix/Hulu, then put TV into deep standby for 1 hour and verify: (a) Pi stays stably powered with zero undervoltage (`vcgencmd get_throttled` == `0x0`), (b) `/dev/hidg0` write fails fast without blocking while TV sleeps, (c) HID re-enumerates cleanly upon TV wake without rebooting Pi.
3. **HDMI-CEC Spike (`HDMI0`, `cec-ctl`):** Verify `hdmi_ignore_cec_init=1` prevents TV auto-wake/input-hijack during `sudo reboot` (3 consecutive reboots). Test `cec-ctl -d0 -t0 --give-device-power-status`, `Image View On`, `Standby`, and `Set Stream Path` to switch to another HDMI port (e.g., HDMI 2). Verify behavior after **overnight standby**.
4. **IR Blaster Spike (`gpio-ir-tx` + `ir-ctl`):** Drive 940 nm IR LED via transistor on GPIO 24; test `SAMSUNG32` `KEY_POWER`, discrete `POWER_ON`, discrete `POWER_OFF`, and `VOL+/-` from realistic behind-TV emitter placement across 10 trials after deep standby.
5. **Power-Cut Resilience Test:** Enable `overlayfs` read-only root + persistent `/var/lib/remotetv`; pull wall power 5 times mid-operation and confirm clean auto-boot + daemon recovery in < 45 s with zero filesystem corruption.
