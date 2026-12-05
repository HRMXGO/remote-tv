# Addendum 01: product topology = TV gadget + phone brain (iOS and Android)

Amends: `docs/plans/fable/remote_tv_20261204_203730_v4.md` (sections 4.2, 4.9, 5.10, 5.11, 6.10, 7).
Status: approved by the owner on 2026-12-05. Where this addendum and v4 disagree, this addendum wins.

## 1. Decision

The product is **a small gadget plugged into the TV plus a phone app. No server and no cloud
are required.**

- **Gadget = executor only** (v4 5.10, 5.11). Target hardware: ESP32-S3 (Wi-Fi, BLE, native USB,
  RMT). It implements the v4 8.4 executor protocol over the remote-executor profile (5.10):
  TLS with a pinned key over Wi-Fi, BLE for setup. Ops: `hid.*` (USB keyboard and consumer
  control to the TV), `ir.*` (RMT, raw Samsung32), `cec.*` (optional, behind a capability flag
  and gated on an isolated CEC front end), `sys.caps`, `sys.health`. Powered from the TV's USB
  port. It can run no language model.
- **Phone = brain.** It hosts everything v4 put in the hub brain: connection manager and Samsung
  drivers (8.1, 6.2), router and channel rules (4.5, 4.6), result statuses (4.7), coordinator
  (4.8), the Tier 1 fast path (6.3), the power and landing sequence (6.6), the tool schema (8.3),
  the risk policy (6.11) and validation. The phone talks to the TV directly over Wi-Fi, and to
  the gadget for CEC, HID and IR.
- **The Raspberry Pi 4 hub and the Python brain stay** as the reference implementation, test
  oracle and development rig. They are not the product.
- **Inkling-2-Mini on home GPU machines** is an optional "power mode" provider over Tailscale or
  the LAN, never required.

## 2. Shared core, native shells

- **Kotlin Multiplatform (KMP)** module `mobile/shared`, with targets JVM (tests), Android,
  and iOS (arm64 and simulator). It contains all brain logic listed above, the executor client
  (8.4 framing over a pluggable transport: TCP+TLS now, BLE later), a Samsung driver (Ktor
  WebSockets and HTTP), the tool schema and JSON validation, and the AI orchestration with a
  `LocalModel` interface implemented per platform.
- **The Python implementation is the oracle.** The shared core's tests run against the existing
  Samsung simulator (`python -m sim`) and the mock executor (`python -m remotetv_exec --mock`),
  and reuse the Python eval set (`hub/remotetv/ai/evals`) for Tier 1 and validation parity.
- **Native shells:**
  - Android: Jetpack Compose, `mobile/androidApp`.
  - iOS: SwiftUI, `mobile/iosApp`, consuming the KMP framework.

  Each shell owns only UI, speech, system surfaces and its `LocalModel` adapter.

## 3. On-device AI, per platform (fallback chain)

| Order | iOS | Android |
|---|---|---|
| 1 | Apple Foundation Models (iOS 26, Apple Intelligence devices), using its tool-calling API mapped to the 8.3 tools | Gemini Nano via ML Kit GenAI / AICore on supported devices. If it has no native tool calling, use JSON output constrained by our schema, then validate. Unverified, so test first |
| 2 | (none: older iPhones fall to 3) | A bundled small open model (Gemma class, 1–4B, int4) through LiteRT-LM / MediaPipe LLM Inference, downloaded on first use with consent |
| 3 | Tier 1 fast path only (always available, instant) | Same |
| Optional | Home GPU server (Inkling-2-Mini, OpenAI-compatible) | Same |

Every model output goes through the same validation and risk policy (v4 6.10, 6.11) as the
Python brain. Speech is on-device: `SpeechAnalyzer` / `SFSpeechRecognizer` on iOS, the on-device
`SpeechRecognizer` on Android 12+.

## 4. Consequences

- The Tier 1 fast path becomes more important: it is the only AI on many Android phones. Widen
  its grammar (synonyms, numbers, the TV's own app names, two-step requests) and measure it on
  the eval set.
- The gadget must be reachable and authenticated without a hub. Gadget pairing moves to the phone:
  BLE provisioning of Wi-Fi credentials plus key-pin exchange (v4 9.1, applied to the gadget).
- The TV token (Samsung WebSocket) is stored on the phone. Each phone that controls the TV gets
  its own token. This is acceptable: the TV shows one Allow prompt per phone.
- Wake-on-LAN is sent by the phone. CEC power-on and IR come from the gadget.
- A second phone in the house is a second brain. The coordinator's single-writer assumption
  (4.8) is relaxed to per-phone coordination, with the gadget serialising its own ops (it already
  has `seq` and TTL per 8.4).

## 5. Build lanes (next)

`shared-core` (KMP), `android` (Compose app + AI chain), `ios` (SwiftUI + Foundation Models;
code only until Xcode is installed), `dongle` (ESP32-S3 firmware, compiled with PlatformIO,
protocol logic unit-tested natively). Brief: `docs/impl2/BRIEF.md`.
