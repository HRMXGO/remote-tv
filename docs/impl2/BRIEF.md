# Build brief 2: phone brain (KMP) + Android + iOS + ESP32-S3 gadget

Read first: `docs/plans/ADDENDUM_01_phone_brain_gadget.md` (the decision), then only the v4
sections your lane needs (`docs/plans/fable/remote_tv_20261204_203730_v4.md`), then the
working Python reference in `hub/` (it is the oracle: same behaviour, same wire formats).
Existing docs: `docs/impl/HUB_API.md`, `docs/impl/SIM.md`, `docs/impl/EXECUTOR.md`.

## Ground rules

- Work ONLY in your lane's paths. Do not edit `hub/`, `sim/`, `web/` or other lanes' paths. If you
  need something from another lane, write it in `docs/impl2/NOTES.md` (append, prefix with
  your lane name) and work against an interface or stub meanwhile.
- Toolchains are not installed on this Mac (no JDK, Android SDK, PlatformIO, Xcode). Install
  what your lane needs with Homebrew or pip (user-level). Record exact install commands in
  your report. Do not install Xcode.
- Tests must not touch the owner's real TV, network devices or any cloud. Use the Python
  simulator (`hub/.venv/bin/python -m sim --port-base <free port>`) and the mock executor
  (`hub/.venv/bin/python -m remotetv_exec --mock ...`), with their own free ports.
- Do not run git commit or push; the coordinator does.
- Move fast. Finish with `docs/impl2/REPORT_<lane>.md` covering: what works, how to build and
  run it, tests and their results, the toolchain installs, deferrals and risks. Reply with its
  path, then stop.

## Lanes

| Lane | Owns | Deliver |
|---|---|---|
| `shared-core` | `mobile/shared/`, `mobile/settings.gradle.kts`, `mobile/build.gradle.kts`, `mobile/gradle*`, `mobile/gradle.properties` | KMP module (JVM, Android, iOS targets declared). Port the brain from `hub/remotetv/core` + `hub/remotetv/ai` (Tier 1, schema, validation, risk policy, planner orchestration with a `LocalModel` interface) and `hub/remotetv/tv` (Samsung driver over Ktor). Add an executor client (8.4 framing, TCP+TLS transport). JVM tests against the Python simulator and mock executor, plus Tier 1 parity with the Python eval set. **Within 30 minutes, publish the public API** (`docs/impl2/SHARED_API.md`: the entry-point class, commands, state flow, the `LocalModel` interface) so `android` and `ios` can code against it. Owns the Gradle wrapper and root build files. |
| `android` | `mobile/androidApp/` (+ include it in `mobile/settings.gradle.kts` by appending one line) | Compose app: pairing with the TV (Allow prompt flow) and the gadget, remote screen (D-pad, swipe pad, volume, inputs, app grid, keyboard to the TV), hold-to-talk with the on-device `SpeechRecognizer`, NL box, outcome feed, Quick Settings tile. `LocalModel` chain: Gemini Nano (ML Kit GenAI) → LiteRT-LM small model (download on demand) → Tier 1 only. Build a debug APK with the Android command-line tools. Until `shared-core` lands, use the API in `SHARED_API.md` with a temporary fake. |
| `ios` | `mobile/iosApp/` | SwiftUI app with the same screens, consuming the KMP framework (`import Shared`). `LocalModel` adapter on Apple Foundation Models with tool calling for the 8.3 tools, speech via `SpeechAnalyzer`/`SFSpeechRecognizer`, Control Center control. It cannot be compiled (no Xcode): write complete code, an XcodeGen or Xcode project spec, and `mobile/iosApp/README.md` with build steps. Reuse useful parts of the existing `ios/` sources; do not edit `ios/`. |
| `dongle` | `firmware/esp32s3/` | PlatformIO project (ESP-IDF or Arduino framework, your choice; justify it). Executor protocol 8.4 over TLS on Wi-Fi (remote profile 5.10), BLE provisioning (Wi-Fi credentials + key pin), TinyUSB HID keyboard + consumer control, RMT IR raw Samsung32 with the encoding from `hub/remotetv_exec`, `sys.caps`/`sys.health`, CEC behind a disabled capability flag. Must compile for `esp32-s3-devkitc-1`. Put the protocol, framing and IR encoding in pure C/C++ units tested with a PlatformIO `native` env. Add a host conformance script that runs the Python executor contract tests against a device address (it can't run tonight; just make it ready). |
