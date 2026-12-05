# Remote TV: hub hardware audit

Domain audit 2 of 5. Desk research only; nothing here was tested on hardware.

**Evidence legend.** **[V]** = confirmed in a cited source read during this audit. **[U]** = unverified; must be settled in the Phase 0 spike.

## 1. Scope

The physical connector between our system and the TV: Raspberry Pi 4 prototype (USB gadget mode, HDMI-CEC, IR, power), what each physical channel can do on a Samsung TV, and the path to an ESP32-S3-class dongle. Includes the brain/executor split as it affects hardware.

## 2. Sources consulted

| # | Source | Used for |
|---|---|---|
| H1 | PiKVM v2 docs, https://docs.pikvm.org/v2/ | Pi 4 USB-C gadget mode and power/data splitting |
| H2 | Splitter products: https://www.pishop.us/product/pikvm-usb-power-data-splitter/ , https://shop.pimoroni.com/products/usb-c-pwr-splitter | Off-the-shelf parts and their caveats |
| H3 | Linux kernel CEC admin guide, https://docs.kernel.org/admin-guide/media/cec.html | Pi CEC support, waking displays with no hotplug, tools |
| H4 | ESPHome `hdmi_cec`, https://esphome.io/components/hdmi_cec/ | CEC on ESP32-S3/C3: wiring, electrical warning, messages |
| H5 | Espressif USB device stack, https://docs.espressif.com/projects/esp-idf/en/v6.0/esp32s3/api-reference/peripherals/usb_device.html ; USB PID program, https://github.com/espressif/usb-pids | ESP32-S3 composite HID, endpoint limits, free PID |
| H6 | Samsung support keyboard page, https://www.samsung.com/in/support/tv-audio-video/how-to-connect-a-usb-keyboard-in-samsung-smart-tv/ | What a USB keyboard does on a Samsung TV |
| H7 | Tasmota IR code list, https://tasmota.github.io/docs/Codes-for-IR-Remotes/ | Samsung discrete power IR codes |
| H8 | Raspberry Pi 4 product brief, https://pip-assets.raspberrypi.com/categories/545-raspberry-pi-4-model-b/documents/RP-008344-DS-2-raspberry-pi-4-product-brief.pdf ; measurements https://pidramble.com/node/27 | Power requirement and idle draw |
| H9 | HDMI licensing summary, https://symmetryelectronics.com/blog/what-are-the-licensing-costs-associated-with-hdmi ; https://www.hdmi.org/adopter/index | Cost of shipping an HDMI connector |
| H10 | Samsung community threads on USB power in standby, https://eu.community.samsung.com/t5/tv/usb-power-settings/td-p/1014763 | TV USB ports and standby |
| H11 | Samsung IP Control worksheet (see Samsung audit S1) | Anynet+ guidance |

## 3. State of the art and constraints

### 3.1 Raspberry Pi 4 as a USB keyboard and mouse

- "Only the USB-C port that receives power is capable of acting as a USB Device" [V] H1. The four USB-A ports are host only.
- The same port must therefore take power and carry data to the TV. PiKVM documents three ways: a ready-made USB-C power/data splitter, a splitter built from a USB power blocker, or a soldered Y-cable [V] H1.
- The Pi 4 needs a 5 V / 3 A supply [V] H8. A TV USB port offers 0.5 A or 1.0 A [V] H10, so the TV cannot power a Pi 4. The splitter must stop the Pi's supply from back-feeding the TV port [V] H2.
- One vendor warns its splitter is outside the USB specification and intended for the official supply [V] H2.
- Linux side [U, standard practice]: `dtoverlay=dwc2` in peripheral mode, `libcomposite` via configfs, HID functions exposed as `/dev/hidg0..n`. A composite device can carry keyboard, relative mouse and consumer-control reports.
- The Pi Zero 2 W has separate power and data ports, which is electrically simpler, but the brief fixes the Pi 4 [V] H1.

### 3.2 What a USB keyboard does on a Samsung TV

Samsung's own table [V] H6:

| Key | TV function |
|---|---|
| Arrows, Enter, Esc | Move focus, select, back |
| Windows key | Open TV settings |
| F1 to F4 | Red, green, yellow, blue |
| F5 | Home |
| F6 | Source |
| F7 | Channel list |
| F8 | Mute |
| F9 / F10 | Volume down / up |
| F11 / F12 | Channel down / up |

Limits: the mouse works only in the browser and pointer-aware apps [V] H6. Older manuals note some models do not support USB HID keyboards [V as manual excerpt]. Text entry inside third-party apps is inconsistent in community reports [U]. No documented keyboard key for power [U]. Whether Consumer Control usages (play/pause, volume) are honoured is unknown [U].

### 3.3 HDMI-CEC from the Pi

- Raspberry Pi is a mainline-supported CEC transmitter; tools are `cec-ctl`, `cec-compliance`, `cec-follower` from v4l-utils [V] H3.
- "Some displays when in standby mode have no HDMI Hotplug Detect signal," yet CEC still works. The documented wake is `cec-ctl --playback` then `cec-ctl -t0 --image-view-on`, sent while the adapter is unconfigured (physical address f.f.f.f). It must be the **first** message, and it does not work on hardware that sets `CEC_CAP_NEEDS_HPD` [V] H3. Whether the Pi 4 driver sets that flag is [U].
- The brief states CEC is on micro-HDMI 0. CEC on HDMI 1 is [U].
- Useful messages (HDMI-CEC specification opcodes; ESPHome confirms `0x44 0x6D` power-on and `0x36` standby [V] H4):

| Purpose | Message | Samsung behaviour |
|---|---|---|
| Wake TV | Image View On `0x04`; or User Control Pressed `0x44` + Power On `0x6D` | Needs Anynet+ ON [U] |
| Standby | Standby `0x36` | [U] |
| Read power state | Give Device Power Status `0x8F` → Report `0x90` | [U], high value if it works |
| Read active input | Request Active Source `0x85` → Active Source `0x82` | [U] |
| Switch to hub's port | Active Source `0x82` with our address | Standard one-touch play |
| Switch to another port | Active Source with a different physical address | Non-standard; [U] |
| Volume | User Control Pressed volume up/down/mute | [U] when TV speakers are in use |

- Samsung's integrator guidance says some partners require Anynet+ OFF because it "can disrupt communication" [V] H11. CEC is also the channel most affected by other devices on the bus (soundbars, consoles).

### 3.4 Infrared

- Samsung TVs use a 32-bit protocol at about 38 kHz. Community lists give discrete codes: ON `0xE0E09966`, OFF `0xE0E019E6`, toggle `0xE0E040BF` [V] H7. Model coverage is [U].
- IR is the only channel that needs neither network standby nor Anynet+. It needs line of sight to the TV's receiver and gives no feedback.
- Pi: an IR LED with a transistor driver on a PWM-capable GPIO using the kernel `pwm-ir-tx` or `gpio-ir-tx` overlay and `ir-ctl` [U, standard practice]. An optional receiver allows learning codes.

### 3.5 Power and placement

- Pi 4 idle draw is about 2.1 to 2.9 W by third-party measurement [V] H8. The hub is always on from a wall supply, which is what lets it wake the TV.
- Samsung TV USB ports appear to lose power in standby in user reports; there is no official statement [U] H10.
- The hub occupies one HDMI input and one USB port on the TV.

### 3.6 ESP32-S3-class dongle

- Native full-speed USB device with TinyUSB; composite HID is supported; endpoints are limited (about six), so keyboard + mouse + consumer control must be budgeted [V] H5.
- CEC by bit-banging one GPIO is proven in ESPHome on ESP32-S3 and C3; the bus is 3.3 V; HDMI pin 13 is CEC, pin 17 ground, pin 18 +5 V, pin 19 hotplug (5 V, needs a divider) [V] H4.
- **Electrical warning:** a GPIO must not see bus voltage while the dongle is unpowered. ESPHome recommends a small signal relay or a level shifter such as TXS0102 or TCA9517 [V] H4.
- HDMI +5 V (pin 18) is driven by the source, so a dongle cannot draw power from the TV's HDMI port [U, per HDMI convention]. It must be powered over USB.
- Wi-Fi and Bluetooth LE are on-chip; Bluetooth Classic is not [U]. Flash encryption, secure boot and OTA are available [U].
- An ESP32-S3 cannot host LLM orchestration comfortably and should not hold cloud keys. It is an executor only.
- Free USB product IDs are available under Espressif's vendor ID by pull request [V] H5.
- Shipping a product with an HDMI connector implies an HDMI Adopter agreement: third-party summaries cite about $5,000 per year plus $1 per unit at low volume, or $10,000 per year plus $0.04 to $0.15 per unit [V as third-party summary] H9. Not confirmed against the licensor's current schedule.

## 4. Required design elements

1. **Brain/executor boundary by the "needs a wire" rule.** The executor does only physical I/O: USB HID, CEC, IR, and WoL emission. Everything that needs only IP (Samsung WebSocket, REST, UPnP, SmartThings) lives in the brain. This keeps the executor small enough for an ESP32.
2. **One executor protocol** used between brain and executor on the Pi (over a local socket) and unchanged over Wi-Fi to a dongle. Primitives only: HID report, CEC frame, IR frame, WoL packet, status.
3. **Two processes on the Pi**, so the boundary is enforced from day one.
4. **USB-C power/data splitter** in the bill of materials, with a continuity check procedure before first connection to the TV.
5. **CEC wake sequence** that sends Image View On first and handles the unconfigured-adapter case.
6. **IR emitter on a lead** placed at the TV's IR window; optional receiver for learning.
7. **HID attach control**: ability to detach and re-attach the gadget, in case a permanently attached keyboard changes TV behaviour.
8. **Executor health and evidence signals**: USB bus state (configured, suspended, detached), CEC bus traffic, hotplug level. These double as TV power evidence.
9. **Dongle electrical protections**: CEC line isolation when unpowered; TV VBUS used as a sense input when the dongle has its own supply.

## 5. First-degree consequences

- The Pi prototype needs one extra part (the splitter) and careful wiring. A wrong cable can back-power the TV's USB port.
- CEC and IR give the hub two power-on paths independent of the TV's network state.
- HID gives a typing and navigation path independent of Samsung's network API.
- The executor can be absent. The same brain runs with network channels only, which makes the value of the hardware measurable.

## 6. Second-degree consequences

- **Compatibility:** HID and IR are largely brand-neutral; CEC behaviour is brand-specific in the details. A future second TV brand reuses the executor unchanged.
- **Failure modes:** HID writes fail or block when the TV's USB port is suspended; CEC physical address is unknown while the TV sleeps; another CEC device may answer or fight for the bus; IR is blind and fails silently; an attached keyboard may suppress the on-screen keyboard for people still using the Samsung remote.
- **Security:** the executor is a keystroke injector. Its command socket must never be reachable unauthenticated from the LAN.
- **Dongle power dilemma:** powered from the TV's USB port, the dongle is dead when the TV is off and cannot wake it. Powered from the wall, it needs a second cable. This is a product decision.
- **Cost and licensing:** an HDMI plug on a commercial dongle carries licensing cost; a USB + IR dongle does not. The spike should measure how much CEC actually adds on Samsung before committing.
- **Support:** two cables into the TV, a splitter and an IR lead are a lot to ask of a non-technical user. The prototype is for learning; the product needs fewer parts.
- **Thermal:** a Pi 4 behind a warm TV needs a passive heatsink case.

## 7. Open decisions

| ID | Decision | Options | Needed to decide |
|---|---|---|---|
| HW-1 | HID gadget always attached or attach on demand | Always (fast) vs on demand (no side effects, 1 to 2 s enumerate [U]) | Spike observation of side effects |
| HW-2 | Dongle power | TV USB only; wall supply; both | Measured USB power in standby; WoL reliability |
| HW-3 | Dongle carries HDMI/CEC or is USB + IR only | With CEC; without | Measured marginal value of CEC; licensing cost |
| HW-4 | Pi 4 hub uses Ethernet or Wi-Fi | Ethernet preferred | Placement in the owner's home |
| HW-5 | IR emitter required or optional | Required; optional add-on | Power-on results for CEC and WoL |
| HW-6 | Dongle link to the TV for keys | USB HID; Bluetooth LE HID | Whether the target TV pairs reliably with a BLE keyboard [U] |
| HW-7 | Which splitter product | PiKVM splitter; other | Availability; continuity test |

## 8. Recommended tests and diagnostics

**Feasibility spike S2 (CEC), Pi 4 HDMI 0 to a TV HDMI input:**

1. `cec-ctl --playback`; `cec-ctl -S` shows the TV and other devices. Record topology.
2. TV on: Give Device Power Status; Request Active Source. Record replies while on each input and inside an app.
3. Standby message; confirm the TV sleeps; poll power status during the transition.
4. From standby at 1 min, 1 h, overnight: Image View On as the first message, 10 trials each. Record success and time to picture. Repeat with User Control Pressed Power On.
5. Check whether the adapter needs hotplug (`cec-ctl` capability listing) and what the hotplug line does in standby.
6. Try switching to another HDMI port by announcing its physical address.
7. Send volume and navigation user-control codes to the TV; record which are honoured.
8. Repeat steps 2 to 4 with a soundbar or console attached. Repeat the Samsung network spike with Anynet+ ON and OFF and compare key delivery.

**Feasibility spike S3 (USB HID):**

1. Verify the splitter with a multimeter: no continuity between the supply's 5 V and the TV-side VBUS pin.
2. Bring up a composite gadget (keyboard, mouse, consumer control). Confirm the TV enumerates it and whether it shows a notification.
3. Walk Samsung's key table; record what each key does on this model. Try consumer-control usages.
4. Type into search fields in the owner's top 5 apps. Record which accept text.
5. With the gadget attached, check whether the on-screen keyboard still appears for the Samsung remote, and whether WebSocket text input still works.
6. Measure TV USB port voltage in standby with a USB meter. Observe gadget state across 10 TV power cycles.
7. Measure detach/attach time.

**Feasibility spike S4 (IR):** send discrete ON, discrete OFF and toggle from 0.5 m and from the planned mounting position, 20 trials each; verify with CEC power status.

**Standing diagnostics:** executor self-test (loopback of each channel where possible), CEC bus monitor log, USB state log, counters per channel, hub temperature.
