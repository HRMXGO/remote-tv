# Report: lane `dongle` (ESP32-S3 gadget firmware)

Paths: `firmware/esp32s3/` only (plus an append to `docs/impl2/NOTES.md`). No commits. Nothing was flashed, and
no real TV, network device or cloud was touched.

## Summary

- The firmware **compiles for `esp32-s3-devkitc-1`**: ESP-IDF 5.4 via PlatformIO, RAM 15.3% (50 KB static) and
  flash 40.2% (1.27 MB of a 3 MB app partition).
- The protocol, framing, IR encoding, HID reports, keys and provisioning payloads live in a **pure C++17 core**.
  The core passes **23/23 native unit tests**, and its IR and HID outputs are checked against golden vectors
  generated from the Python executor.
- The firmware's own engine and TLS server also build as a **host program (`hostsim`)**. The **black-box conformance
  suite** passes **21/21** against it, over TLS with the pin and HMAC client auth. The same suite passes
  **14/14, with 7 skipped**, against the Python mock executor (the oracle). The skips are gadget-only or sim-only
  checks.
- A JVM (JSSE) client completes the TLS handshake with the gadget's server. It computes the same SPKI pin and gets
  its HMAC `hello` accepted, so shared-core's `RawSocketJvm` approach interoperates.

## What works (and where)

| Piece | Status | Code |
|---|---|---|
| 8.4 framing (4-byte BE length + JSON, 1..16 KiB, streaming decoder, poisoned on error) | done, unit-tested | `lib/rtvcore/src/rtv/framing.*` |
| Executor engine: port of `hub/remotetv_exec/server.py` (the details are in the list after this table) | done, unit- and conformance-tested | `lib/rtvcore/src/rtv/engine.*` |
| 5.10 remote rules: 500 ms with no frames releases held keys; 2 s with no frames drops that connection's queued requests; no valid hello within 5 s closes the connection | done, tested | `engine.cpp` `check_silence` |
| Client authentication in `hello`: kid + nonce + HMAC-SHA256 with a per-phone 256-bit key (up to 4 phones, each revocable) | done, tested, known-answer vector shared with the ios/shared-core lanes | `rtv/keystore.*`, `rtv/sha256.*` |
| `sys.caps`, `sys.health` (addendum ops) and `sys.trace` (dev builds: recent HID/IR output) | done | `engine.cpp` |
| Samsung32 IR: identical to `hub/remotetv_exec/ir.py` (golden vectors incl. repeats), packed into 1 µs RMT symbols with >32767 µs splitting | done, tested | `rtv/samsung32.*` |
| RMT IR TX on GPIO4: 38 kHz / 33% hardware carrier, async transmit + poll, `E_IR` on failure or timeout | compiles, untested on hardware | `src/device/ir_rmt.*` |
| TinyUSB composite HID: interface 0 is a boot keyboard; interface 1 is mouse (ID 1) + consumer (ID 2). Bus-powered, remote wakeup off. `E_USB_DOWN` unless `configured`; `E_USB_TIMEOUT` after 100 ms | compiles, untested on hardware | `src/device/usb_hid.*` |
| TLS link: TCP 7878, TLS 1.2 ECDHE-ECDSA. A P-256 key and self-signed certificate are generated on the device at first boot and kept in NVS; the pin is the SHA-256 of the SPKI. At most 3 connections; slow peers dropped | done; tested on the host with the same code | `src/net/server.*`, `src/net/identity.*` |
| BLE provisioning (NimBLE): the ios lane's GATT layout plus a `key` characteristic. LE Secure Connections with a static passkey; writes only inside a window; status notifications | compiles, untested on hardware; payload logic unit-tested | `src/device/ble_prov.*`, `rtv/prov.*` |
| Wi-Fi station with backoff reconnect, error words (`auth`, `no_ap`, `link`) and mDNS `_rtv-exec._tcp` | compiles, untested on hardware | `src/device/wifi.cpp` |
| Wake-on-LAN from the gadget (`wol.tx`, UDP broadcast :9). Lets iOS wake the TV without the broadcast entitlement | compiles; engine path tested with a fake | `src/device/hal_esp.cpp` |
| Provisioning windows (BOOT button) | compiles | `src/device/main.cpp` |
| CEC | engine rules done and tested with a fake HAL (5.4: no broadcast Standby, Active Source denied, wake-only when unregistered); **capability off on the gadget** (`RTV_CEC_ENABLED 0`) | `engine.cpp`, `config.h` |
| Host conformance script, ready for a device (`--target tls://ip:7878 --pin … --kid … --key …`) | done; run tonight against hostsim and the Python oracle | `conformance/` |

The engine port covers:
- `hello` must come first, and `seq` must strictly increase.
- One FIFO queue per channel (hid, cec, ir, ctl), depth 32.
- `E_BUSY` when a queue is full, and `E_EXPIRED` for TTL on the gadget's clock.
- Pacing at `max_key_hz` 25, a hold cap of 5000 ms, and 30 ms taps.
- `hid.seq` reports how many keys were `sent` when it fails partway.
- All keys are released on disconnect and on `flush`.
- Events have a 256-entry buffer; when it fills, the oldest are dropped and an `overflow` event is sent.

### Why ESP-IDF and not Arduino

- **TLS server.** The link is a TLS server with an on-device X.509 identity. That needs mbedTLS server and X.509
  writer settings and buffer sizes in `sdkconfig.defaults`.
- **USB descriptors.** We need our own composite HID descriptor and `TINYUSB_HID_COUNT=2` through `esp_tinyusb`.
- **RMT carrier.** RMT with a hardware carrier and non-blocking transmit fits the single-threaded executor loop.
- **BLE and storage.** NimBLE with SC and a passkey, plus NVS, are all first-class in ESP-IDF. Arduino-ESP32 hides
  most of this behind precompiled config and fixed descriptor classes.

### Platform pin

The platform is pinned to `espressif32@6.10.0` (ESP-IDF 5.4.0, mbedTLS 3.6). The current platform 9.0.0 ships
ESP-IDF 6.1 with mbedTLS 4, which has a different crypto API. The host build uses Homebrew `mbedtls@3` 3.6.8, the
same major version as the device.

## How to build and run

```bash
cd firmware/esp32s3
tools/check.sh                                   # all hardware-free checks below, in order
pio test -e native                               # unit tests
pio run -e hostsim                               # host program: .pio/build/hostsim/program
pio run -e esp32-s3-devkitc-1                    # firmware.bin
pio run -e esp32-s3-devkitc-1 -t upload -t monitor   # flash via the UART port; log prints pin_sha256 + BLE passkey
# conformance
../../hub/.venv/bin/python conformance/run_conformance.py --python-mock    # vs the Python oracle
../../hub/.venv/bin/python conformance/run_conformance.py --hostsim        # vs the firmware's code on the Mac
../../hub/.venv/bin/python conformance/run_conformance.py --target tls://<ip>:7878 --pin <hex> --kid <kid> --key <hex>
```

`hostsim` is a test executor for the other lanes:
`.pio/build/hostsim/program --port 7878 --key p1:<64 hex>`. It prints
`{"ready":true,"port":…,"pin_sha256":…}`. `--no-auth` and `--plain` exist for development.
`firmware/esp32s3/README.md` covers the layout, provisioning flow, wiring (IR LED driver on GPIO4) and the two
USB ports.

## Tests and results (2026-12-05, `tools/check.sh`, exit 0)

| Suite | Result |
|---|---|
| `pio test -e native` (Unity, `test/test_core`): framing, Samsung32 against the Python golden vectors, RMT packing, HID against the Python golden vectors, SHA-256 / RFC 4231 HMAC, key store + hello auth (incl. known-answer test), BLE payloads; engine (fake HAL and fake clock) with protocol violations, tap timing, pacing, TTL/busy, long press/hold cap/disconnect release, 5.10 silence rules, flush, mouse, CEC rules, IR, events/overflow, ctl/status/sys ops, seq partial failure, auth | **23/23 pass** |
| Conformance vs the Python mock executor (unix socket) | **14 pass, 7 skip** (sim-only fault injection, gadget-only `sys.*`, auth, pin, 5.10) |
| Conformance vs hostsim (TLS + pin + HMAC auth; three runs in a row) | **21/21 pass** each time |
| JSSE interop (Java 17 `SSLSocket` + HMAC hello against hostsim) | TLSv1.2 `ECDHE_ECDSA_WITH_CHACHA20_POLY1305`; pin equal; hello and `hid.key` OK |
| `pio run -e esp32-s3-devkitc-1` | **SUCCESS**: one benign `-Wmissing-field-initializers` warning from IDF's temperature-sensor macro |

Hardware tests have not been run. The rest of this section records what the conformance suite already covers and
what it skips.

The conformance suite (`conformance/test_conformance.py`) is a black-box port of `hub/tests/test_exec_server.py`:
- Where the Python tests read the mock's log, the suite reads `sys.trace`.
- Where they poke the mock TV, it uses the hostsim's `sim.*` ops.
- If the target lacks those ops, the affected checks are skipped.

On a device, these checks skip: USB unplug, fault injection and event floods.

The suite stays inside these limits:
- It never sends `wol.tx` to a device.
- It never sends the IR power-off code.
- Its keys are harmless (arrow, letters, Home, volume up).

## Toolchain installs (exact)

```bash
brew install platformio            # PlatformIO Core 6.2.0 (formula 6.2.0_1)
brew install mbedtls@3             # 3.6.8, keg-only; hostsim links it from /opt/homebrew/opt/mbedtls@3
pio pkg install -g -p "platformio/espressif32"   # installed platform 9.0.0 + toolchains (NOT used, see pin)
pio pkg install -g -p "platformio/espressif32@6.10.0" -t "platformio/framework-espidf"
                                   # platform 6.10.0; this -t also pulled framework-espidf 6.1.1 (unused)
# first `pio run -e esp32-s3-devkitc-1` then fetched framework-espidf@3.50400.0 (ESP-IDF 5.4.0) and, through the IDF
# component manager, espressif/esp_tinyusb + espressif/tinyusb + espressif/mdns (versions in dependencies.lock)
# first `pio test -e native` fetched platform native 1.2.1, tool-scons, ArduinoJson 7.4.3, Unity 2.6.1
```

The unused platform 9.0.0 and framework-espidf 6.1.1 (~530 MB) can be removed with
`pio pkg uninstall -g -p platformio/espressif32@9.0.0` and `pio pkg uninstall -g -t platformio/framework-espidf@4.60101.0`.

openjdk@17 was already installed (shared-core lane) and was used only for the JSSE check.

## Contract decisions for other lanes (also in NOTES.md)

- **Transport.** Matches what shared-core and ios already built: TLS on 7878 with an SPKI SHA-256 pin. No client
  certificates; TLS 1.2 only.
- **New requirement: `hello` must carry `kid` + `auth`** (see the format in the "What works" table). Without it the
  gadget answers `E_PROTO "auth: …"` and closes the connection. **shared-core's `ExecutorClient` does not send it
  yet**, so until it does the phone apps can reach `hostsim --no-auth` but not a real gadget. The ios report says it
  is waiting for that same change.
- **BLE.** The ios lane's layout is adopted, plus `8F2E0005` **key**; the ios lane has already implemented it.
  Pairing uses a **static passkey** (iOS shows the system prompt) instead of "Just Works".
- **Heartbeats.** The brain must send `heartbeat` about every 200 ms while connected. Otherwise held keys are
  released at 500 ms and queued requests are dropped at 2 s.
- **New ops and limits.** `wol.tx` works on the gadget. `sys.caps` and `sys.health` were added. At most 3
  connections.

## Deferrals

- **No hardware run.** The USB HID enumeration on a Samsung TV, RMT output, BLE pairing, Wi-Fi and the NVS paths are
  compiled but have never executed. The first bench session should:
  1. Flash and read the log.
  2. Plug in the native USB port and check enumeration.
  3. Pair with nRF Connect using the passkey, write a key and Wi-Fi.
  4. Run the conformance script against the device.
  5. Capture IR with a receiver and compare it to the generator (plan S4).
- **CEC** is not implemented on the device. The engine rules are ready, but a GPIO bit-banged CEC driver and an
  isolated front end (plan 5.11) are needed; the capability is reported as `false`.
- **`ir.learn`**: no receiver is fitted; `ir_rx=false`.
- **No OTA or signed releases** (plan 9.8). There is a single factory partition.
- **Revocation is coarse.** Revoking a key closes every session, not only that phone's.
- **No throttling of failed `hello` attempts** beyond the 5 s pre-hello limit and the 3-connection cap. The 256-bit
  keys make online guessing pointless, but a LAN peer can keep the slots busy (DoS).
- Product items: the USB PID is Espressif's test VID/PID 0x303A:0x4002, and the passkey label needs printing at
  manufacture.

## Risks

1. **Bus power from the TV (OD-14).** If the TV cuts USB power in standby, the gadget is off and cannot send IR power
   ON or WoL. The phone's own WoL is then the only way to wake the TV. Whether the owner's set keeps the port powered
   is unknown. Declared MaxPower is 500 mA; Wi-Fi transmit peaks at 300 mA or more, and some TV ports may brown out.
2. **TV compatibility of the composite HID** (report IDs on interface 1) is unverified. The keyboard is a plain boot
   interface, which is the safest choice. The plan's open question remains: does an attached keyboard suppress the
   TV's on-screen keyboard (T2)?
3. **`sys.trace` is on in this build** (`RTV_TRACE 1`). Any authenticated phone can read the last 64 HID reports, which
   can include typed text. It must be off in product builds.
4. **Blocking spots in the single-threaded loop.** HID writes can block for up to 100 ms when the TV stops polling,
   and a future CEC HAL is synchronous. Either delays other channels; neither breaks the protocol.
5. **Heap under three TLS sessions plus BLE plus Wi-Fi** has not been measured on the device. Static RAM is 50 KB;
   each mbedTLS session needs roughly 16 KB in + 4 KB out plus the handshake. `sys.health` reports `heap_min` to check
   this.
6. **Behaviour differences from the Python executor**, all deliberate:
   - auth in `hello`;
   - `sys.*` ops;
   - `cec`/`hdmi`/`usb.rebind` answer `E_UNSUPPORTED`;
   - a JSON `null` for `ttl_ms` falls back to the default instead of being rejected;
   - error message wording differs.

   Error codes and delivery classes match.
