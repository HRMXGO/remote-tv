# Domain Audit: iOS App & User Experience (`ios_app_ux`)

- **Date:** 2026-12-04
- **Domain:** iOS app ergonomics, voice/keyboard input, quick controls, trackpad fallback, Bonjour discovery, local network permissions, phone-to-hub transport, and OS integration
- **Status:** Feasibility & domain audit (iOS first; Android out of scope)

---

## 1. Scope

Define the iOS application UX, audio/speech pipeline, LAN discovery, transport layer, and Apple platform constraints required so the iPhone genuinely outperforms a physical Samsung remote in speed, comfort, and reliability.

---

## 2. Sources Consulted

- **Apple Developer Documentation — Speech Framework** (`SFSpeechRecognizer`, iOS 17/18 on-device recognition; **`SpeechAnalyzer` / `SpeechTranscriber` / `SpeechDetector`** introduced in iOS 26 via Swift `AsyncSequence` streaming volatile + finalized results).
- **Apple Developer Documentation — `Network.framework`** (`NWBrowser`, `NWConnection`, `NWProtocolTLS`, `NWProtocolWebSocket`, `includePeerToPeer`), Bonjour TXT records, `NSLocalNetworkUsageDescription`, `NSBonjourServices`.
- **Apple Developer Documentation — App Transport Security (ATS) & Security/Keychain** (`NSAllowsLocalNetworking`, `URLSessionDelegate` / `sec_protocol_options_set_verify_block` SPKI SHA-256 TOFU pinning, `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`).
- **Apple App Store Review Guidelines — Section 2.5.9**: Prohibition on hijacking/repurposing physical iPhone hardware volume buttons (including silent-audio workarounds) for third-party non-media device control.
- **Apple Developer Documentation — iOS 18+ `WidgetKit` `ControlWidget`, `AppIntents`, `AppShortcuts`, Siri & Action Button**: Background local-network intent execution from Control Center, Lock Screen, and iPhone Action Button.

---

## 3. Current State of the Art and Constraints

### 3.1 Why Most Phone TV Remote Apps Fail (UX Failure Analysis)
Phone remotes routinely lose to physical remotes on **time-to-first-action** and **eyes-free ergonomics**:
1. Unlock phone -> find app -> wait for reconnect/discovery (3–6 s) -> tap tiny button -> miss because there's no tactile bump.
2. Dictating a command takes 3 seconds of dead silence waiting for cloud STT endpointing before anything happens.
3. Typing on a phone keyboard doesn't work in half the TV apps, or doesn't tell the user whether the TV actually received the text.

To beat the Samsung SolarCell remote, the iOS app must optimize for **instant wake-to-action (< 1 s reconnect)**, **hold-to-talk OR tap-to-talk with streaming on-device STT**, **eyes-free gesture/haptic feedback**, and **zero-friction OS entry points (Lock Screen / Control Center / Action Button)**.

### 3.2 Speech-to-Text (STT) on iOS: `SpeechAnalyzer` vs. `SFSpeechRecognizer`

| Aspect | `SpeechAnalyzer` + `SpeechTranscriber` (iOS 26+) | `SFSpeechRecognizer` (`requiresOnDeviceRecognition = true`, iOS 17–25) | Cloud STT (Whisper API / Deepgram / etc.) |
| :--- | :--- | :--- | :--- |
| **Execution** | 100% on-device (Apple Neural Engine) | 100% on-device | Remote cloud |
| **Streaming / Latency** | Native Swift `AsyncSequence`; rapid volatile partials + low-latency finalization | Callback-based partials; reliable on-device once warmed (~150–350 ms post-speech) | Network upload + server VAD (~400–900 ms) |
| **Privacy** | Raw audio never leaves iPhone | Raw audio never leaves iPhone | Sends household room audio to third-party servers |
| **Offline / LAN-Only** | Yes | Yes | No |
| **Custom Vocabulary** | Limited / contextual strings | `contextualStrings` (great for app names like "Hulu", "Plex", "HDMI 2", macro names!) | Custom prompt biasing |

**Design Implication:** Abstract STT behind an iOS `SpeechInputProvider` protocol:
- Default to **100% on-device STT**: use **`SpeechAnalyzer`** on iOS 26+ and **`SFSpeechRecognizer` (`requiresOnDeviceRecognition = true` + `contextualStrings` seeded with TV app names & user macros)** on iOS 17/18/25 fallback.
- Support **Push-to-Talk (PTT) AND Tap-to-Talk**:
  - **PTT (hold button, speak, release):** Eliminates VAD silence wait completely! Release signals exact end-of-speech -> fastest possible latency (**saves 250–500 ms** on every command!).
  - **Tap-to-Talk (with VAD auto-stop):** Convenient when resting phone on couch; uses aggressive endpointing (~350 ms silence after speech) + early fast-path speculative matching on stable partial transcripts (optional, only for non-destructive read/playback cues, or commit immediately on endpoint).
- **Audio Session Quirk:** Pre-warm `AVAudioEngine` / `AVAudioSession` (`.playAndRecord` or `.record` with `.measurement` / `.voiceChat` mode; avoid ducking/stopping AirPlay/music unnecessarily unless recording is active!) only while the app is foregrounded and mic permission is granted, so mic start latency stays **< 80 ms** (cold `AVAudioEngine.start()` can take 250–400 ms!).

### 3.3 Core Interaction Surfaces & Ergonomics
1. **Primary Screen (Thumb-Zone First, Zero Clutter):**
   - **Top Status Pill:** Live TV connection badge (`Living Room TV • On • Vol 22 • Netflix (est.)`), active AI mode badge (`Local` / `Cloud`), and one-tap TV switcher.
   - **Quick Controls Bar (Deterministic, Tier 0 — zero AI latency):** Power (tap/long-press menu for On / Art Mode / Full Off), Volume `-` / slider / `+`, Mute, Play/Pause, Back, Home, Input picker.
   - **Central Interactive Stage (Swipeable / Tabbed):**
     - **Voice + Command Bar (Hero):** Large thumb-reachable **Hold-to-Talk / Tap-to-Talk** mic button + live streaming transcript chip + immediate **Action Feed** showing what the Hub executed (e.g., `✓ Volume set to 18 (UPnP, 42ms)` + `Undo` chip where reversible!).
     - **Keyboard Input Sheet:** Full iOS keyboard that sends text to TV with clear mode indicator (`Direct IME` / `USB Keyboard` / `Search Macro`) + explicit status toast if the active TV app ignores direct typing.
     - **Trackpad / D-Pad Hybrid Pad:** Large dark thumb-pad with CoreHaptics tactile clicks (`UIImpactFeedbackGenerator`): swipe Up/Down/Left/Right -> discrete D-pad keys (NOT raw pointer, unless user explicitly toggles "Browser Pointer Mode" for USB HID mouse!), tap -> `KEY_ENTER`, two-finger tap -> `KEY_RETURN`, long-press -> menu/options. Works **eyes-free**!
2. **Teach-Once Macro Recorder UI:**
   - Guided modal: "Name this shortcut (e.g., Game Mode On)" -> live D-pad pad where every tap is forwarded to the TV in real time AND recorded with timestamps -> "Test Replay" button -> "Save to Hub".
3. **iOS System Surfaces (Beating the Physical Remote on Access Time):**
   - **iOS 18+ `ControlWidget` (Control Center & Lock Screen):** Mute, Play/Pause, Power On/Off, Open Voice Remote — executed via `AppIntents` without unlocking or launching the full app (note: verify background local-network execution limits in iOS spike; local network permissions in widget extensions can require main-app entitlement/shared App Group Keychain!).
   - **Action Button & Siri (`AppShortcutsProvider`):** Bind iPhone Action Button directly to "Voice Command TV" (opens app straight into active listening!) or "Mute TV".
   - **Hardware Volume Buttons — Compliance Warning:** Per **App Store Review Guideline 2.5.9**, do NOT hijack the iPhone's physical volume buttons via silent-audio hacks if App Store distribution is planned. (Preserve as an **Open Decision** for personal sideloaded/TestFlight-only builds vs. App Store builds!)

### 3.4 Discovery, Permissions & Phone-to-Hub Transport
1. **Local Network Discovery (`NWBrowser` + Bonjour):**
   - Hub advertises `_remotetv._tcp.` via Avahi (Pi 4) or mDNSResponder (ESP32-S3) with TXT metadata: `v=1`, `hub_id=<uuid>`, `name=<friendly>`, `cap=net,cec,ir,hid`, `fp=<spki_sha256_prefix>`.
   - `Info.plist` MUST declare:
     - `NSLocalNetworkUsageDescription`
     - `NSBonjourServices`: `["_remotetv._tcp"]`
     - `NSMicrophoneUsageDescription`
     - `NSSpeechRecognitionUsageDescription`
     - `NSCameraUsageDescription` (for QR pairing scan)
     - `NSAppTransportSecurity` -> `NSAllowsLocalNetworking = true` (scoped strictly to local network, never `NSAllowsArbitraryLoads`).
   - **Fast Reconnect Strategy:** Cache the Hub's last known local IP + port alongside its Bonjour service name. On app foreground, race **direct TLS reconnect to cached IP** (succeeds in **30–80 ms**!) against **`NWBrowser` Bonjour resolution** (handles DHCP IP changes automatically in 200–800 ms).
2. **Transport Protocol (Phone <-> Hub):**
   - Single multiplexed **WebSocket over TLS 1.3 (`wss://`)** using `Network.framework` (`NWConnection` + `NWProtocolTLS` + `NWProtocolWebSocket`) with custom `sec_protocol_options_set_verify_block` verifying the **TOFU-pinned SPKI SHA-256** stored in Keychain.
   - Why persistent `wss://` over REST-per-command?
     - Eliminates TCP+TLS handshake overhead (~40–100 ms per tap) during rapid D-pad / volume taps.
     - Enables **bidirectional push**: Hub streams real-time TV state changes (e.g., CEC detected TV turned on via physical remote), streaming LLM step progress (`Launching YouTube...`, `Waiting for app...`), and instant confirmation/error banners.
   - Use REST over the same TLS port ONLY for one-shot pairing (`/v1/pair`) and bulk diagnostic/export downloads (`/v1/diagnostics`).

---

## 4. Required Design Elements

1. **Sub-100ms Foreground Reconnect Engine:** Dual-race cached-IP + Bonjour resolver with automatic reconnection on Wi-Fi transitions (`NWPathMonitor`), cleanly displaying offline/reconnecting banners without losing queued voice intent.
2. **Unified `SpeechInputProvider`:** On-device `SpeechAnalyzer` (iOS 26+) / `SFSpeechRecognizer` (iOS 17–25) with PTT (default fast mode) + Tap-to-Talk (VAD mode), seeded with TV app names and Hub macro vocabulary.
3. **Eyes-Free Haptic D-Pad / Trackpad:** Swipe-to-D-pad with `CoreHaptics` directional feedback, plus explicit toggle for USB HID relative cursor mode (only shown when Hub reports `hid` capability).
4. **Transparent Action Feedback & Undo Strip:** Every voice/AI command displays interpreted intent, executed tool(s), transport used, and latency (optional dev overlay), plus an `Undo` button for reversible actions (volume delta, mute toggle, power, last input switch).
5. **Graceful Local-Network Permission UX:** Detect `NWBrowser.State.waiting` / `POSIXError.EHOSTUNREACH` when user denied Local Network permission and guide them straight to `UIApplication.openSettingsURLString` with clear explanation.
6. **App-Only / Direct-TV Fallback Readiness:** Structure iOS networking cleanly behind a `RemoteTransport` protocol so the app talks to a Hub by default, while remaining architecturally capable of a future "Direct Samsung LAN Mode" without UI rewrite.

---

## 5. First-Degree Consequences

- Push-to-Talk + pre-warmed on-device STT + persistent `wss://` cuts voice-to-TV latency dramatically while keeping raw room audio 100% on the iPhone.
- Swipe-to-D-pad with haptics solves the eyes-free usability problem that plagues grid-of-buttons phone remotes.
- Control Widgets + Action Button integration drops time-to-mute or time-to-voice-command to **< 1 second from a locked phone**.

---

## 6. Second-Degree Consequences

- **Compatibility:** iOS minimum deployment target matters: `SpeechAnalyzer` requires iOS 26, `ControlWidget` requires iOS 18, while `SFSpeechRecognizer` + `NWBrowser` work back to iOS 17. Recommending **iOS 18.0 minimum** (with `@available(iOS 26, *)` progressive enhancement for `SpeechAnalyzer`) balances modern Control Widgets with broad iPhone compatibility.
- **Security:** Self-signed Hub TLS certificates trigger ATS errors unless validated via custom `NWProtocolTLS` / `URLSessionDelegate` SPKI pinning. Naive `NSAllowsArbitraryLoads` or skipping cert validation is unacceptable (would allow any rogue LAN device to spoof the Hub and steal auth tokens or inject commands). Keychain items must use `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` (and Shared Keychain Access Group if Control Widgets/App Intents need Hub credentials in background!).
- **Performance:** Keeping a persistent `wss://` open drains negligible battery while foregrounded, and iOS automatically suspends sockets seconds after backgrounding. The app MUST gracefully close/suspend on `scenePhase == .background` and immediately resume on `.active` without leaking stale sockets or showing phantom "Connected" state.
- **Failure Modes:**
  - *iPhone switches to cellular / VPN (Tailscale / corporate VPN) while on home Wi-Fi:* Bonjour discovery or local LAN IP routing can break if VPN forces all traffic through tunnel (split-tunnel disabled). Mitigation: detect VPN/non-Wi-Fi path via `NWPathMonitor`, display clear banner ("Not on home Wi-Fi / VPN blocking LAN"), and optionally support explicit Hub hostname/IP over Tailscale/LM Link mesh.
  - *On-device STT asset not downloaded yet:* `SFSpeechRecognizer` (`requiresOnDeviceRecognition = true`) or `SpeechAnalyzer` fails if the user's locale speech model isn't downloaded on the iPhone. Mitigation: check `supportsOnDeviceRecognition` / asset status on onboarding and surface download prompt + instant keyboard fallback.
  - *iOS Widget Extension Local Network Limit:* Background `AppIntent` network calls from a Lock Screen `ControlWidget` may fail on some iOS builds if the main app hasn't been granted Local Network access or if sockets time out quickly (`[UNVERIFIED]` exact timeout window for `ControlWidget` LAN `NWConnection` on iOS 18/26 — test in spike!).
- **Support:** Provide an in-app "Connection & Latency Diagnostics" screen showing Bonjour discovery status, pinned Hub fingerprint, RTT ping, TV driver health, and one-tap sanitized log export.
- **Rollout:** Start with **personal TestFlight / Xcode dev signing** (freeing early UX iteration from App Store review cycles), while keeping App Store compliance (e.g., Guideline 2.5.9 volume buttons, privacy strings) clean in case the project is later published publicly.

---

## 7. Open Decisions

1. **Distribution Target (Personal/TestFlight vs. Public App Store):**
   - Affects whether hardware volume-button remapping is strictly forbidden (Guideline 2.5.9), whether sideloaded experimental features are allowed, and whether onboarding needs polished non-technical UX.
2. **Minimum Supported iOS Version:** iOS 18.0 (with iOS 26 `SpeechAnalyzer` progressive enhancement) vs. iOS 26.0 only (simpler codebase, drops `SFSpeechRecognizer`).
3. **Default Voice Trigger Mode:** Hold-to-Talk (lowest latency) vs. Tap-to-Talk (hands-free after tap) — plan supports both, decide which is the default primary gesture.
4. **Remote Access Outside Home LAN:** Strictly home Wi-Fi only in Phase 1, or optional remote access via owner's Tailscale/WireGuard VPN mesh?

---

## 8. Recommended Tests and Diagnostics (Including Feasibility Spike)

### iOS Feasibility Spike (Target: 2–3 Hours Before Full UI Build)
1. **On-Device STT Latency Benchmark:** Build a minimal SwiftUI harness on the owner's actual iPhone comparing `SpeechAnalyzer` (if on iOS 26) vs. `SFSpeechRecognizer(requiresOnDeviceRecognition: true)` across 30 TV commands (including "Netflix", "Hulu", "YouTube", "HDMI 2", "Filmmaker Mode"). Measure mic-start latency, partial transcript time, and end-of-speech -> final transcript p50/p95.
2. **Bonjour + TOFU TLS Pinning Spike:** Stand up a mock TLS WebSocket server advertising `_remotetv._tcp` via Avahi on Pi/Linux; verify `NWBrowser` discovery, `NWProtocolTLS` SPKI SHA-256 pinning (confirming mismatching cert is **rejected**!), background-to-foreground reconnect time (< 100 ms cached IP, < 800 ms after IP change), and VPN-active failure messaging.
3. **`ControlWidget` / `AppIntent` LAN Spike:** Test a single Lock Screen `ControlWidget` ("Mute TV") hitting the mock local TLS endpoint over Wi-Fi while the phone is locked/unlocked; verify latency and reliability.

### Automated Tests & UX Telemetry
- XCUITests for onboarding QR scan (mocked payload), permission-denied recovery flow, offline/reconnect state transitions, and keyboard/trackpad input throttling.
- Client-side latency tracing: stamp `t_ptt_release`, `t_stt_final`, `t_ws_send`, `t_hub_ack`, `t_tv_done` on every command to continuously validate end-to-end latency budgets.
