# Remote TV gadget firmware (ESP32-S3)

The gadget from addendum 01: an **executor only**. The phone is the brain; this board turns the
plan's 8.4 executor requests into USB HID reports (keyboard, mouse, consumer control) and Samsung32 IR,
over a TLS link it authenticates. It is set up over BLE. CEC is behind a capability flag that stays off.

## Framework: ESP-IDF 5.4 (via PlatformIO), not Arduino

- **TLS server control.** The link is a TLS 1.2 *server* on the gadget with a self-signed P-256 certificate
  generated on the device and pinned by the phone. That needs mbedTLS's server, X.509 writer and buffer sizes
  set in `sdkconfig.defaults`, which ESP-IDF exposes and Arduino-ESP32 hides behind a precompiled config.
- **USB descriptors.** `esp_tinyusb` takes our own composite configuration (boot keyboard interface + mouse/consumer
  interface, bus-powered, remote wakeup clear, plan 5.6) and Kconfig `TINYUSB_HID_COUNT=2`. Arduino's `USBHID*`
  classes fix their own descriptor layout.
- **RMT with a hardware carrier** (`rmt_apply_carrier`) and asynchronous transmit/poll, which the single-threaded
  executor loop needs. NimBLE with LE Secure Connections + static passkey; NVS for keys and bonds.
- Platform pinned to `espressif32@6.10.0` (ESP-IDF 5.4.0, mbedTLS 3.6). Platform 9.x brings ESP-IDF 6 / mbedTLS 4,
  whose crypto API differs.

## Layout

```
lib/rtvcore/src/rtv/   pure C++17, no platform headers (unit-tested on the host)
  framing.*            8.4 frames: 4-byte BE length + JSON, 1..16 KiB, streaming decoder
  engine.*             the executor: port of hub/remotetv_exec/server.py as a non-blocking state machine
  samsung32.*          IR timing generator (identical to hub/remotetv_exec/ir.py) + RMT symbol packing
  hid_reports.*        keyboard / mouse / consumer reports (identical to hub/remotetv_exec/hid.py)
  keystore.*           per-phone 256-bit keys + hello HMAC check
  prov.*               BLE characteristic payloads (wifi, key, info, status)
  sha256.*             SHA-256 / HMAC-SHA256
  hal.h                hardware interface the engine drives
src/net/               TLS server (mbedTLS + BSD sockets + select) and the TLS identity; device AND host
src/device/            ESP-IDF: app_main, TinyUSB HID, RMT IR, Wi-Fi + mDNS, NimBLE provisioning, NVS, HAL
src/host/              "hostsim": the same engine + TLS server on macOS with a fake HAL and sim.* ops
test/test_core/        Unity tests (PlatformIO `native`); golden.h is generated from the Python oracle
conformance/           black-box contract suite (pytest) + runner, for the gadget, hostsim or the Python executor
tools/check.sh         everything that runs without hardware
```

## Build, test, flash

Toolchain: `brew install platformio mbedtls@3` (PlatformIO fetches the ESP32 toolchain and ESP-IDF on first build).

```bash
cd firmware/esp32s3
tools/check.sh                        # unit tests, hostsim, conformance x2, firmware build
pio test -e native                    # 23 unit tests of the pure core
pio run -e esp32-s3-devkitc-1         # firmware (.pio/build/esp32-s3-devkitc-1/firmware.bin)
pio run -e esp32-s3-devkitc-1 -t upload -t monitor    # flash over the "UART" USB port, then watch the log
```

The DevKitC-1 has two USB ports: **UART** (console, flashing) and **USB** (native, the HID gadget that goes to the TV).

First boot log shows what a product label would carry:

```
I (..) rtv: Remote TV gadget rtvg-3f2a9c fw 0.1.0
I (..) rtv: pin_sha256 8c1e...                 <- the phone pins this
I (..) rtv: BLE passkey 482913, 0 phone key(s)  <- typed on the phone when pairing
```

## Provisioning (BLE)

Service `8F2E0001-2A8C-4C1E-9D5A-72656D6F7465` (layout from the ios lane, see `docs/impl2/NOTES.md`):

| UUID | Access | Payload |
|---|---|---|
| `8F2E0002-…` info | read (authenticated link) | `{"id","fw","proto":[1],"caps":{…},"pin_sha256","port":7878,"keys"}` |
| `8F2E0003-…` wifi | write (authenticated, window) | `{"ssid":"…","psk":"…"}` |
| `8F2E0004-…` status | read + notify | `{"state":"idle|connecting|connected|failed","ip","port","err","key"}` |
| `8F2E0005-…` key | write (authenticated, window) | `{"kid":"phone-a","key":"<64 hex>"}`, `{"op":"revoke","kid":…}`, `{"op":"clear"}` |

- Advertises as `RemoteTV-<6 hex>` only inside a **window**: 10 min after power-up while no phone key exists, or
  120 s after holding **BOOT** for 2 s. Holding BOOT 10 s erases phone keys and Wi-Fi (the TLS identity stays).
- Pairing is LE Secure Connections with the static **passkey** (MITM-protected); info/wifi/key need that link.
- Flow on the phone: read info (pin) → write key → write wifi → wait for `status.state == "connected"` → open the
  executor link to `ip:7878` with the pin, kid and key. mDNS also advertises `_rtv-exec._tcp`.

## Executor link (plan 5.10)

TCP 7878, TLS 1.2 (ECDHE-ECDSA), pin = SHA-256 of the certificate's SPKI. Then 8.4 frames. `hello` must carry
`kid`, `nonce` (16..128 chars) and `auth = hex HMAC-SHA256(key, "rtv-exec-hello-v1|" + kid + "|" + nonce)`; otherwise
`E_PROTO "auth: …"` and the connection closes. 500 ms without frames from the presser releases a held key; 2 s without
frames drops that connection's queued requests; no valid hello within 5 s closes the connection; at most 3 connections.

Ops: the 8.4 set plus `sys.caps`, `sys.health`, and `sys.trace` (dev builds, `RTV_TRACE`, recent HID/IR output).
Caps: `kbd mouse consumer ir_tx wol` true; `cec ir_rx hdmi_out usb_rebind` false.

## Hardware (prototype)

- ESP32-S3-DevKitC-1 (N8 or N8R8). Native USB port → TV USB port (power + HID).
- IR: GPIO4 → 1 kΩ → NPN (e.g. 2N2222/S8050) base; 940 nm IR LED + ~22 Ω from 5 V to the collector; emitter to GND.
  Put the LED on a lead at the TV's IR window.
- BOOT (GPIO0) is the provisioning button.

## Conformance against a device

```bash
hub/.venv/bin/python firmware/esp32s3/conformance/run_conformance.py \
    --target tls://<gadget ip>:7878 --pin <pin_sha256> --kid bench --key <64 hex written over BLE>
```

Runs without a phone: write a bench key with any BLE tool (nRF Connect) to the key characteristic, then use the same
kid/key here. Tests that need `sim.*` (USB unplug, fault injection, event floods) skip on a device. With a TV attached
the suite really presses keys (arrow up, letters a-e, F5 = Home, volume up, a 200 px mouse move and click) and sends IR
discrete power ON and volume up, and `wol.tx` is not exercised on a device. Run it with the TV on a neutral screen,
never during someone's viewing (plan 13.9).
