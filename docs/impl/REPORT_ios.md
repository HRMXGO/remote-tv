# Lane Report: `ios` (Native SwiftUI iOS App)

## Summary

Built the native SwiftUI iOS app (`ios/RemoteTVApp/`), WidgetKit Control Center / Lock Screen extension (`ios/RemoteTVControlExtension/`), shared SwiftPM core package (`ios/RemoteTVKit/`), XcodeGen project specification (`ios/project.yml`), and build documentation (`ios/README.md`), fully aligned with **Plan Section 7**, **Plan Section 8.2**, and **`docs/impl/HUB_API.md`**.

Because Xcode is not installed on this Mac (only macOS Command Line Tools with Swift 6.2.4 and `MacOSX.sdk`), the core library (`RemoteTVKit`) was architected as a cross-platform Swift 6 package so all networking, wire protocol codecs, TLS certificate pinning, clock sync, credential isolation, early-commit matching, and ViewModel state logic compiled and executed tonight with zero warnings and zero errors. All iOS-only SwiftUI, UIKit, AVFoundation, Speech, AppIntents, and WidgetKit files were syntax-verified with `swiftc -parse -swift-version 6` and all `.plist` / `.entitlements` files passed `plutil -lint`.

---

## What Works

### 1. Shared Core Library (`ios/RemoteTVKit`) — Compiled & Verified Tonight
- **Wire Protocol & Models (`Protocol/HubModels.swift`, `Protocol/HubMessages.swift`, `Protocol/ULID.swift`, `Protocol/PairingQR.swift`):**
  - 26-character Crockford Base32 ULID generator/validator.
  - Complete Plan 8.2 + `docs/impl/HUB_API.md` envelope and message codec (64 KiB frame limit enforced, unknown fields/types tolerated): `session.hello`/`session.welcome` (with `caps`, `device_id`, optional `credential`), `ping`/`pong`, `tv.prewarm`, `state.update` (with `evidence`, `volume_mode`, string/object `channels`, numeric/string `running.step`), `cmd.key` (`tap`/`down`/`hold`/`up` + `hold_id`), `cmd.tool`, `kbd.open`/`kbd.close`/`kbd.state` (with `prefill`)/`kbd.set_method`/`cmd.text`, `cmd.pointer`, `listen.start`/`listen.stop`, `nl.request`/`nl.final`/`nl.route`/`nl.early`/`nl.plan`/`nl.progress`/`nl.confirm`/`nl.ask`/`nl.gate`/`nl.answer`/`nl.cancel`/`nl.result` (with `text` & `undo`), and all 13 `HubErrorCode` values.
  - Pairing QR URI parser/formatter for `rtv://pair?h=<hub-id>&a=<address>&p=8443&c=<cert_sha256>&s=<secret>`, IPv6 bracket formatting, and `PairRequest` supporting both 128-bit `secret` and 8-char human `code` (`K7QM-3XPD`).
- **Security (`Security/CertificatePinning.swift`, `Security/CredentialStore.swift`):**
  - Shared `HubTrustSessionDelegate` implementing `SecTrustCopyCertificateChain` + leaf DER SHA-256 base64url constant-time comparison (ignoring cert validity dates per Plan 7.2), plus TOFU/plain-HTTP dev option.
  - `KeychainCredentialStore` enforcing Plan 7.3 two-tier credential isolation: `full_credential` (`kSecAttrAccessibleWhenUnlockedThisDeviceOnly`, private app group) vs `quick_credential` & `cert_sha256` (shared Keychain Access Group resolved dynamically via `$(AppIdentifierPrefix)` in `Info.plist`, toggled between `AfterFirstUnlockThisDeviceOnly` and `WhenUnlockedThisDeviceOnly` on unlock-policy changes).
  - `AppGroupSettingsStore` for non-secret settings shared with the WidgetKit extension.
- **Transport & Discovery (`Transport/`):**
  - `HubHTTPClient`: `GET /v1/health`, `POST /v1/pair` (secret & code), `GET /v1/state`, `GET /v1/apps`, `POST /v1/quick` (2 s deadline), `POST /v1/command` (5 s deadline). Ephemeral `URLSession` with cookies disabled, `Authorization: Bearer` header only, and no `Origin` header.
  - `HubWebSocketClient`: `/v1/ws` over pinned TLS (or dev WS), 5 s `ping`/`pong` RTT/2 clock sync (`HubClockSync` populating `sent_hub_ms`), `tv.prewarm` on connect/foreground, 300 ms initial reconnect backoff, and press-and-hold credit refresh every 100 ms capped at 5 s (15 steps max for `volume_up`).
  - `BonjourHubBrowser`: `NWBrowser` for `_remotetv._tcp`, parsing TXT keys `id`, `v`, `pair` and detecting local-network denial via `kDNSServiceErr_PolicyDenied` (`-65570`).
  - `QuickActionRunner`: standalone executor for Control Center / Lock Screen intents that reads App Group settings + shared Keychain credentials and fails closed when locked under "Require Unlock".
- **Domain & State (`Domain/`, `State/RemoteStore.swift`):**
  - `EarlyCommitMatcher` & `PartialStabilityTracker`: closed early-safe set (`volume_up`, `volume_down`, `mute`, `unmute`, `play`, `pause`) rejecting numbers/navigation/OK, with 150 ms stability gate (default OFF per OD-23 & `HUB_API.md`).
  - `CuratedAppCatalog`, `TVSetupChecklist` (model-year paths for 2020–2021, 2022–2023, 2024+), and `DemoHubSession` (full in-app simulated TV & hub for Demo Mode / App Review).
  - `@MainActor @Observable RemoteStore` coordinating pairing, optimistic UI, holds (releasing all active holds on backgrounding), NL lifecycle, prompt expiry countdown timers, keyboard revisions, activity feed, and Connection Doctor diagnostics.

### 2. Native SwiftUI iOS App (`ios/RemoteTVApp`) — Complete & Syntax-Verified
- **Onboarding & Pairing (`OnboardingFlowView.swift`, `QRScannerView.swift`):** foreground Local Network settle + Bonjour hub list, AVFoundation QR scanner (`rtv://pair?...`), manual IP + 8-char code/secret pairing (with TLS/dev-HTTP toggle), two safety questions (soundbar, switched power strip), required TV settings, and one-tap Demo Mode.
- **Remote Screen (`RemoteScreenView.swift`, `HoldRepeatButton.swift`, `SwipePointerPadView.swift`, `NLPromptSheetView.swift`):** live TV state header, honest outcome banner (`Done` only for `verified`; `Sent`/`Toggled` otherwise) with tap-to-edit transcript, Undo, and "Didn't work?", stopped-sequence mid-menu warning, Hold-to-Talk voice button with live partials (`SpeechRecognizerService`), typed NL input, adaptive volume (slider when `absolute`, −/mute/+ when `relative`), press-and-hold repeat buttons, switchable Swipe / D-Pad / Pointer pad (1-finger swipe = arrow, tap = OK, 2-finger tap = Back, haptics per key), media row, inputs sheet, and interactive `nl.confirm`/`nl.ask`/`nl.gate` sheet with countdown timer and gate D-pad.
- **Other Screens:** `AppsGridView` (curated + hub-installed grid, search, foreground badge, add by ID), `TVKeyboardSheetView` (whole-field `cmd.text` revisions, Auto/TV/USB method switcher, owner remember toggle, USB Clear TV Field, secret/password switch, AutoFill content-type picker, partial typing alert), `ShortcutsView` (app search launcher, HDMI inputs, quick presets, honest Teach Mode deferral note), `ActivityFeedView`, `SettingsView`, `ConnectionDoctorView`, and `TVChecklistView`.
- **Voice (`SpeechRecognizerService.swift`):** requests Mic + Speech permissions in context, uses `SFSpeechRecognizer` with `requiresOnDeviceRecognition = true`, enforces fail-closed on-device-only in Local-only mode, and includes an `#available(iOS 26.0, *)` seam for `SpeechAnalyzer`/`SpeechTranscriber`.

### 3. Control Center / Lock Screen Extension (`ios/RemoteTVControlExtension`) — Complete & Syntax-Verified
- `QuickActionIntent` (`.alwaysAllowed`) and `LockedQuickActionIntent` (`.requiresLocalDeviceAuthentication`) sharing `QuickActionRunner` for the closed quick-action list (`play_pause`, `pause`, `mute_on`, `mute_toggle`, `volume_down`, `volume_up`).
- `QuickTVControlWidget` & `LockedTVControlWidget` (`ControlWidget`, iOS 18+), reloaded via `ControlCenter.shared.reloadControls(ofKind:)` when the Settings unlock policy changes.
- **No `AppShortcutsProvider`** compiled in (per Plan 7.3 & 9.7).

---

## How to Run

1. **Run core package verification today (macOS Command Line Tools, no Xcode):**
   ```bash
   cd ios/RemoteTVKit
   swift run RemoteTVKitVerifier
   ```
2. **Build and run the full iOS app once Xcode 16+ is installed:**
   See `ios/README.md` for both XcodeGen (`brew install xcodegen && cd ios && xcodegen generate && open RemoteTV.xcodeproj`) and manual Xcode setup, signing/entitlements steps, and connecting to either TLS port 8443 or `--fake-tv --no-tls --pair`.

---

## Tests and Results

| Check | Command | Result |
|---|---|---|
| `RemoteTVKit` Swift 6 compilation + 8 offline verification suites | `cd ios/RemoteTVKit && swift run RemoteTVKitVerifier` | **PASS (8/8 passed, 0 failed, 0 compiler warnings)** |
| Swift 6 syntax parse across all 24 iOS App, Widget Extension, and Swift Testing files | `swiftc -parse -swift-version 6` on each `.swift` file in `RemoteTVApp/`, `RemoteTVControlExtension/`, `RemoteTVKit/Tests/` | **PASS (24/24 files parsed cleanly)** |
| Property list & entitlements XML validation | `plutil -lint RemoteTVApp/Info.plist RemoteTVApp/RemoteTVApp.entitlements RemoteTVControlExtension/Info.plist RemoteTVControlExtension/RemoteTVControlExtension.entitlements` | **PASS (4/4 OK)** |
| `swift test` (Swift Testing target) | `cd ios/RemoteTVKit && swift test` | **Blocked locally** — `Testing.framework` is not included in standalone macOS Command Line Tools; `RemoteTVKitVerifier` runs the identical 8 test suites locally and `RemoteTVKitTests` is ready for Xcode. |
| `xcodebuild` / iOS Simulator compile & run | Not run | **Blocked locally** — Xcode and iPhoneOS/iPhoneSimulator SDKs are not installed on this Mac (expected per brief). |

Verified suites in `RemoteTVKitVerifier`:
1. `ULID format, ordering, and validation` — PASS
2. `Pairing QR parse, round-trip, default port, and IPv6 formatting` — PASS
3. `HUB_API.md session.welcome, state.update, nl.result, kbd.state, nl.confirm codec` — PASS
4. `Certificate SHA-256 base64url vector and constant-time match` — PASS
5. `HubClockSync ping/pong RTT/2 estimate` — PASS
6. `EarlyCommitMatcher closed set and 150 ms stability gate` — PASS
7. `Keychain unlock policy & QuickActionRunner fail-closed when locked` — PASS
8. `RemoteStore Demo Mode end-to-end (volume, undo, loudness confirm, search keyboard prefill)` — PASS

---

## Deferrals (Per Tonight's Scope)

- **Teach Mode (`path.record`, `path.save`, path editing) & Custom Macros (`run_macro`):** Deferred per MVP brief; Shortcuts view clearly communicates this.
- **Multi-phone pairing invite (`pair.invite` QR generation) & member role management (`pair.promote`/`demote`/`revoke`):** Deferred per MVP brief ("roles beyond owner" out of scope tonight; `HUB_API.md` grants all phones `role: "owner"` tonight).
- **Backup, signed update transfer (`update.*`, `backup.*`), and ESP32 AccessorySetupKit dongle provisioning:** Deferred per MVP brief.
- **iOS 26 `SpeechAnalyzer` / `SpeechTranscriber` concrete audio-buffer pipeline:** Guarded behind `#available(iOS 26.0, *)` metadata seam; uses `SFSpeechRecognizer(requiresOnDeviceRecognition = true)` across iOS 18+ until iOS 26 SDK and Spike S5 benchmarks are available.

---

## Known Risks & First-Compile Checks in Xcode

1. **Uncompiled iOS SDK frameworks:** Because no iOS SDK is installed on this Mac, UIKit/SwiftUI/WidgetKit/AppIntents/AVFoundation/Speech API signatures in `RemoteTVApp/` and `RemoteTVControlExtension/` were syntax-checked (`swiftc -parse`) rather than typechecked against `iPhoneOS.sdk`. Minor Swift 6 concurrency or `ControlWidget` initializer adjustments (especially `AppIntentControlConfiguration` / `ControlWidgetButton` signatures across Xcode 16.x point releases) may be needed on the first Xcode build.
2. **ATS & self-signed IP literals (Plan Spike S7):** `Info.plist` sets `NSAllowsLocalNetworking = true` on both the app and the extension. Real-device testing on iOS 18+ must verify whether `URLSession` + `HubTrustSessionDelegate` permits self-signed pinned TLS to raw IPv4/IPv6 literals in the WidgetKit extension process without additional `NSExceptionDomains` entries.
3. **Keychain Access Group & App Group provisioning:** Developers building with a personal or custom Team ID must enable **App Groups** (`group.com.remotetv.shared`) and **Keychain Sharing** on both targets in Xcode and verify `AppIdentifierPrefix` expansion in both `Info.plist` files.
4. **Local-network permission in extension:** Per Plan 7.3, the user must open the main app at least once in the foreground and accept the Local Network prompt before Lock Screen / Control Center quick actions can reach the hub.
