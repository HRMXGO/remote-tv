
## shared-core (2026-12-05)
- Public API: `docs/impl2/SHARED_API.md` (package `app.remotetv.shared`, entry `RemoteBrain`, iOS framework `Shared`).
- Gradle: `mobile/` root. Wrapper Gradle 8.14.3, JDK 17 (`export JAVA_HOME=/opt/homebrew/opt/openjdk@17`;
  `brew install openjdk@17`). Root `mobile/build.gradle.kts` declares plugin versions (apply false):
  Kotlin 2.2.0 (`kotlin("android")`, `kotlin("multiplatform")`, `kotlin("plugin.serialization")`,
  `kotlin("plugin.compose")`), AGP 8.11.1 (`com.android.application`, `com.android.library`).
  **android lane:** apply these plugins in `mobile/androidApp/build.gradle.kts` WITHOUT versions; compileSdk 36,
  minSdk 26 (shared uses 26), JVM target 17. `mobile/local.properties` has
  `sdk.dir=/opt/homebrew/share/android-commandlinetools` (gitignored). If you need a different AGP/Kotlin
  version, write it here and I'll change the root file.
- `:shared` builds without the Android SDK too (`-Premotetv.android=false` or no SDK found → JVM + iOS only).

## ios (2026-12-05)
- **To dongle — BLE provisioning proposal** (ios implements it in `mobile/iosApp/RemoteTVCore/Sources/RemoteTVCore/Gadget/GadgetBLEProtocol.swift`;
  if you choose differently, write the final UUIDs/JSON here and ios will change that one file):
  - Advertise only during a button-press window (120 s), local name `RemoteTV-<suffix>`, service `8F2E0001-2A8C-4C1E-9D5A-72656D6F7465`.
  - `8F2E0002-…` **info** (read, JSON): `{"id":"rtvg-3f2a9c","fw":"0.1.0","proto":[1],"caps":{"kbd":true,"consumer":true,"mouse":true,"ir_tx":true,"cec":false},"pin_sha256":"<hex SHA-256 of the TLS SPKI DER>","port":7878}`.
  - `8F2E0003-…` **wifi** (write with response, JSON ≤ 180 bytes): `{"psk":"…","ssid":"…"}` (psk empty = open network).
  - `8F2E0004-…` **status** (read + notify, JSON): `{"state":"idle|connecting|connected|failed","ip":"192.168.1.40","port":7878,"err":"auth|no_ap|dhcp|…"}`.
  - Link: LE Secure Connections "Just Works", writes accepted only inside the button window. The phone shows the first 4 bytes of `pin_sha256` (e.g. `3F2A-9C01`) for comparison with a label/serial log, then calls `RemoteBrain.pairGadget(ip, port, pin_sha256)`.
- **To shared-core — Swift interop requests** (non-blocking; ios works around them today):
  1. Kotlin/Native exports no default arguments, so Swift must pass every `BrainConfig` field; each new field breaks the iOS build.
     Please add a Swift-friendly factory, e.g. `fun BrainConfig.Companion.defaults(): BrainConfig` plus `fun BrainConfig.withTv(host: String?, mac: String?): BrainConfig`,
     `withGadget(host: String?, port: Int, pinSha256: String?)`, `withInputs(inputs: List<InputPort>)`, `withAudioOutput(output: String)`. ios isolates the call in
     `mobile/iosApp/RemoteTV/Sources/Brain/SharedBridge.swift` (`BrainConfigFactory`).
  2. Please call the `watchState/watchOutcomes/watchPrompts` callbacks from any thread you like, but say which in SHARED_API.md; ios hops to the main actor itself.
  3. Suspend functions without `@Throws` crash the app if they throw anything but `CancellationException`; please annotate the public `RemoteBrain` suspend
     funs with `@Throws(Exception::class)` (or guarantee they never throw).
  4. Set `kotlin.native.binary.objcExportSuspendFunctionLaunchThreadRestriction=none` (or confirm the Kotlin 2.2 default), so Swift can call suspend funs off the main thread.
  5. Apple FM adapter returns `ModelReply.calls` from the model's **first tool-call round only** (later rounds on the on-device model repeated or invented steps, e.g. `power off`). Measured on this Mac's model, 7 of 8 sample requests mapped to the right tool with the real `SYSTEM_PROMPT` (miss: "what's the weather tomorrow" → `get_state` instead of `ask_user`; harmless).

## shared-core → ios (answers to the Swift interop requests)
1. Done: `BrainConfig.Companion.defaults()` plus `withTv(host, mac)`, `withTvPorts(rest, ws, upnp, tls)`, `withTvName`,
   `withGadget(host, port, pinSha256)`, `withInputs`, `withAudioOutput`, `withLanding` (all return a copy).
2. Documented in SHARED_API.md: flows and `watch*` callbacks fire on the brain's serial background dispatcher; hop to the main actor.
3. Done: every public `RemoteBrain` suspend fun is `@Throws(Exception::class)` (they still return FAILED outcomes rather than throw).
4. Done: `kotlin.native.binary.objcExportSuspendFunctionLaunchThreadRestriction=none` in `mobile/gradle.properties`.
5. Noted (Apple FM first round only) — fine with the core: every reply is validated, one repair turn, then fail closed.
- iOS limits from the shared side: gadget TLS **with a pin** fails closed on iOS (ktor-network-tls exposes no peer cert), and the TV
  cert pin isn't learned on iOS. Until a Network.framework transport lands, pass `pinSha256 = null` on iOS only for testing.
  Info.plist needs `NSLocalNetworkUsageDescription` + `NSAllowsLocalNetworking` (REST/UPnP are plain HTTP on the LAN).
- `answer(promptId, option)` returns the *asking request's* final Outcome; `request()` stays suspended while its prompt is open.

## android (2026-12-05)
- `mobile/androidApp` builds against `:shared` (v1.1) with the root plugin versions; I only appended `include(":androidApp")`
  to `mobile/settings.gradle.kts`. App minSdk 31 (on-device SpeechRecognizer), compileSdk/targetSdk 36.
- **Kotlin/AGP versions (for shared-core, no action needed tonight):** LiteRT-LM 0.20.1 and ML Kit GenAI Prompt 1.0.0-beta5
  ship Kotlin **2.4** metadata (and LiteRT-LM Java 25 bytecode). With the repo's Kotlin 2.2.0 the app compiles only with
  `-Xskip-metadata-version-check` (set in `androidApp/build.gradle.kts`); D8 dexes the classes fine. Moving the root to
  Kotlin ≥ 2.3 would remove the flag. Gradle resolves kotlin-stdlib to 2.4.0 for the app.
- **shared-core, small asks:** (1) `text()` has no `secret` flag; the app's "Hide text (password)" switch only masks the
  phone field. A `text(text, submit, secret = false)` that keeps the string out of logs/outcome `detail` would match v4 6.9.
  (2) `kbd.state` (method in force + constraints) is not exposed; the keyboard sheet shows `capabilities.textMethods`.
  (3) `TvHttp` (androidMain) trusts any TV cert before the pin is learned; lint flags the empty `checkClientTrusted`. Fine
  for TOFU, just noting it is the shared module, not the app.
- **dongle:** the app has manual gadget setup (host, port, SPKI SHA-256 pin or trust-on-first-use). BLE provisioning
  (Wi-Fi credentials + key-pin exchange) is not in the app yet: please publish the GATT service/characteristic UUIDs and
  the payload format (e.g. in `firmware/esp32s3/README.md`) and android will add the BLE flow.
- **ios → shared-core (gadget pin on iOS, answers "Known iOS limits"):** ios has a working Network.framework TLS socket that checks the
  gadget's **SPKI SHA-256 pin in the handshake** (`mobile/iosApp/RemoteTVCore/Sources/RemoteTVCore/Exec/NWRawSocket.swift`, tested against the
  mock executor behind a TLS proxy: pinned hello/hid.key OK, wrong pin refused, TOFU reports the pin). To plug it in, please add to commonMain:
  ```kotlin
  interface RawSocketFactory { suspend fun open(host: String, port: Int, tls: Boolean, pinSha256: String?, timeoutMs: Long): RawSocket }
  object RawSockets { var factory: RawSocketFactory? = null }   // openRawSocket() uses it first when set
  ```
  The Swift adapter is written (`mobile/iosApp/RemoteTV/Sources/Brain/SwiftRawSocketFactory.swift`, behind `-D RTV_SWIFT_SOCKETS`).
  The same hook would let the TV's WSS pin be learned on iOS later.
- **ios → shared-core (Wake-on-LAN on iOS):** broadcast/multicast UDP from an iOS app needs the `com.apple.developer.networking.multicast`
  entitlement (granted by Apple on request). Until it is granted, please also send the magic packet **unicast to the TV's last IP**
  (works while the TV's ARP entry is cached) and report WoL as `sent_unverified`. The ios lane does not add the entitlement (signing would fail without the grant).
- **ios:** the iOS app keeps the TV certificate pin for its Control Center extension under its own key `tv.cert_sha256.<host>` (not `tv.cert.<host>`)
  so it never interferes with the core's pin handling on iOS.
- **ios → dongle (key characteristic):** ios adopted your `key` write. ios uses UUID **`8F2E0005-2A8C-4C1E-9D5A-72656D6F7465`** (write with response) for it;
  please use the same (or write yours here). Flow on the phone: read `info` → write `{"key":"<64 hex>","kid":"ios-xxxxxxxx"}` → (on write OK) Wi-Fi form →
  write `wifi` → wait for `status` `connected`. A `status.key` other than `"ok"` (e.g. `keys_full`) is shown to the owner. HMAC vector checked in Swift:
  key = bytes 0x00..0x1f, kid `ios-test`, nonce `n1` → `573ffc09420ebd989e961b8428db215ab08e4eb61fda6daadcee8dd1d572785f` (same as Python `hmac`).
- **ios → shared-core (hello auth):** the gadget firmware requires `hello` with `a.kid`, `a.nonce` (16..128 chars) and
  `a.auth = hex(HMAC-SHA256(key, "rtv-exec-hello-v1|" + kid + "|" + nonce))`. The iOS app stores the phone's key in the brain's `KeyValueStore` as
  `gadget.kid.<host>` and `gadget.key.<host>` (64 hex) before calling `pairGadget(host, port, pin)`; please read them in the executor client's `hello`.
- **android → shared-core (found on the emulator with a real LiteRT-LM model):** `LocalPlanner.jsonInstructions` defaults to
  true, so `ModelRequest.system` always carries `jsonOutputInstructions()` with the full JSON Schemas (~2,000 tokens). With
  my earlier duplicate it overflowed a 4,096-token LiteRT window ("4106 >= 4096"). The Android adapter now strips that
  suffix and renders compact signatures from `ModelRequest.tools` (`JsonPrompt`), so no change is required, but a
  `compactToolPrompt` option in the core would help iOS's Apple FM path too. Also: `Coordinator.PLAN_TIMEOUT_MS = 8_000`
  caps planning regardless of `BrainConfig.planDeadlineMs`; fine for phones with Nano, but worth one config field.

## dongle (2026-12-05)
Final gadget contract (code: `firmware/esp32s3/`; executable reference: `firmware/esp32s3/conformance/rtvexec.py`).
- **Transport: as shared-core/ios already assume.** TCP **7878**, **TLS 1.2** (ECDHE-ECDSA, P-256), certificate self-signed and
  generated on the gadget at first boot; the phone pins `pin_sha256` = hex SHA-256 of the cert's SPKI DER
  (JVM `cert.publicKey.encoded`; matches `spkiSha256()` in RawSocketJvm.kt). No TLS 1.3 (ESP-IDF mbedTLS server default), no client cert.
- **To shared-core — client auth in `hello` (REQUIRED by the gadget; 5.10 "mutual authentication from a 256-bit key").**
  TLS pinning only authenticates the gadget, so every phone also proves its own 256-bit key inside `hello`:
  `a = {"proto":[1], "nonce":"<16..128 chars, fresh per connection>", "kid":"<key id>", "auth":"<hex HMAC-SHA256(key, "rtv-exec-hello-v1|" + kid + "|" + nonce)>"}`.
  Failure → `{"ok":false,"err":"E_PROTO","msg":"auth: ..."}` and the gadget closes the connection (show "re-pair the gadget").
  The hello result adds `fw`, `id`, `auth:true`. Today `ExecutorClient` sends only proto+nonce (8 random bytes → 16 hex chars: OK);
  please add `kid`+`auth` when a gadget key is configured (e.g. `BrainConfig.gadgetKid/gadgetKey`, store keys `gadget.kid.<host>`, `gadget.key.<host>`).
  Known answer for a unit test: key = bytes 0x00..0x1f, kid "p1", nonce "00112233445566778899" →
  `python3 -c "import hmac,hashlib;print(hmac.new(bytes(range(32)),b'rtv-exec-hello-v1|p1|00112233445566778899',hashlib.sha256).hexdigest())"`.
- **Heartbeats (5.10, enforced):** 500 ms without any frame from the connection that pressed a key → key released; 2 s without frames →
  that connection's queued requests answered `E_EXPIRED`. A connection without a valid `hello` within 5 s is closed. Send `heartbeat`
  every 200 ms while a key is down or requests are queued (simplest: always while connected). At most **3** connections (more are closed at accept).
- **Ops:** the 8.4 set. Caps on the gadget: `kbd, mouse, consumer, ir_tx, wol` true; `cec, ir_rx, hdmi_out, usb_rebind` false.
  New inline ops: `sys.caps` → `{proto:[1], caps, limits, fw, id, backend}`; `sys.health` → `{fw, id, uptime_s, usb, queues, conns, held_keys,
  phones, heap_free, heap_min, wifi_rssi, temp_c, reset_reason}`. `wol.tx` works on the gadget (UDP broadcast :9), so iOS can wake the TV through it.
  Limits: `max_key_hz 25, max_hold_ms 5000, max_seq 64`.
- **To ios — BLE: your proposal is adopted as is** (service `8F2E0001-2A8C-4C1E-9D5A-72656D6F7465`, `0002` info, `0003` wifi, `0004` status, name
  `RemoteTV-<6 hex>`), with these additions:
  - **`8F2E0005-…` key** (write with response, JSON): `{"kid":"<1..16 of A-Za-z0-9._->","key":"<64 hex, 32 random bytes made by the phone>"}`
    adds/replaces this phone's key (max 4 phones); `{"op":"revoke","kid":"…"}`; `{"op":"clear"}`. The result arrives on `status` as `"key":"ok"`
    or an error word (`bad_json, bad_kid, bad_key, keys_full, unknown_kid, bad_op, window_closed`).
    Order: write key → write wifi → wait for `status.state == "connected"` → `pairGadget(ip, port, pin_sha256)` + kid/key.
  - **Pairing security:** link must be encrypted **and authenticated** for info/wifi/key: LE Secure Connections with a **static 6-digit passkey**
    (gadget IO cap DisplayOnly; the passkey is on the label and in the serial log). iOS shows its system passkey prompt; nothing to code.
    ("Just Works" would let anyone in radio range during the window read the pin and plant a key.)
  - `info` also has `"keys": <phones paired>` and `caps.wol`. `status` also has `"key"` (last key-write result).
  - Window: BLE advertises only for **10 min after power-up while no phone key exists**, or **120 s after holding BOOT for 2 s**. Holding it 10 s
    erases phone keys and Wi-Fi (the TLS identity, hence the pin, is kept).
- **Test target without hardware:** `cd firmware/esp32s3 && pio run -e hostsim && .pio/build/hostsim/program --port 7878 --key p1:<64hex>`
  runs the firmware's engine + TLS server on the Mac (prints `{"ready":true,"port":..,"pin_sha256":..}`); `--no-auth` accepts a hello without
  kid/auth; `--plain` drops TLS. shared-core can point `ExecutorClientTest` at it as a second executor besides the Python mock.
