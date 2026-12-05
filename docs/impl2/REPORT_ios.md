# REPORT — lane `ios` (mobile/iosApp)

Date: 2026-12-05. Paths touched: `mobile/iosApp/**` and appended notes in `docs/impl2/NOTES.md`.
Nothing in `ios/`, `hub/`, `sim/`, `web/` or other lanes' paths was edited. No git commits.

## What was built

A complete SwiftUI iPhone app for the phone-brain topology (addendum 01). It consumes the KMP framework
`Shared` (`RemoteBrain`, SHARED_API.md v1.1), plus a pure-Swift package for everything that can be
built and tested without Xcode.

| Area | What | Where |
|---|---|---|
| Kotlin bridge | The only `import Shared` file (plus the FM adapter). It converts Kotlin objects to Swift value types, calls suspend functions via completion handlers, hops `watchState/Outcomes/Prompts/Capabilities` callbacks to the main actor, and builds `BrainConfig` with every field | `RemoteTV/Sources/Brain/SharedBridge.swift` |
| App state | `@Observable BrainController`: lifecycle, settings, outcome feed, prompts (v1.1 confirmation flow), holds with 100 ms refresh and release on background, tools, text, NL, pairing, extension settings sync, "Require unlock" re-keying | `Brain/BrainController.swift` |
| Screens | Onboarding (Bonjour or typed address with REST probe, TV-settings checklist, soundbar question, Allow pairing, gadget). Remote (status strip; NL box; outcome line with tap-to-edit, Undo and "Didn't work?"; hold-to-talk; power/home/back/source/mute; D-pad with hold-repeat; absolute volume slider or −/+; channel; media; swipe pad with pointer mode when the gadget has a mouse; named inputs). Apps grid. Keyboard sheet (method from caps, password masking). Activity feed with steps and channels. Settings (TV, gadget, inputs, sound, AI chain, Control Center unlock policy, developer simulator ports) | `RemoteTV/Sources/Views/**` |
| `LocalModel` on Apple Foundation Models | Native tool calling over the 8.3 tools. JSON Schema → `GenerationSchema` (enums, ranges, nullable, anyOf, arrays). The plan is the model's first tool-call round, read from the transcript. `ask_user` stands alone; a `get_state` preamble is dropped. Greedy sampling, deadline. Errors (unavailable, guardrail, context too large) fall through to the next model | `RemoteTVCore/.../AI/FoundationModelsPlanner.swift`, `RemoteTV/Sources/AI/AppleFoundationModel.swift` |
| Speech | iOS 26 `SpeechAnalyzer` + `SpeechTranscriber` (progressive, assets installed on demand, audio converted to the analyzer's format). Older iOS: `SFSpeechRecognizer` with `requiresOnDeviceRecognition`; if on-device recognition is unavailable, voice is refused (no server fallback) | `RemoteTV/Sources/Speech/SpeechService.swift` |
| Control Center | WidgetKit extension with two control kinds: "TV" (`.alwaysAllowed`) and "TV (unlock first)" (`.requiresLocalDeviceAuthentication`). Closed action list: play/pause, pause, mute, volume ±. It talks to the TV directly with a tiny Samsung WSS sender: token and TV cert pin from the shared keychain group, rate caps of 30/min and 5 volume-up/min, never pairs from a locked phone. No KMP in the extension | `RemoteTVControls/`, `RemoteTVCore/.../Quick/*` |
| Gadget setup | CoreBluetooth flow: button-window scan, then `info` (identity, SPKI pin, caps), then per-phone `key` (HMAC client key, matching the firmware's keystore), then `wifi`, then `status` → `pairGadget(ip, port, pin)`. Short pin shown for comparison | `RemoteTV/Sources/Gadget/GadgetProvisioner.swift`, `RemoteTVCore/.../Gadget/GadgetBLEProtocol.swift` |
| Gadget TLS pin on iOS | `NWRawSocket`: Network.framework TLS that checks SHA-256 of the leaf's SPKI in the handshake (DER parser for SPKI), plus 8.4 framing. Swift adapter to the Kotlin `RawSocket` is written behind `-D RTV_SWIFT_SOCKETS`, waiting for a shared-core hook | `RemoteTVCore/.../Exec/*`, `Brain/SwiftRawSocketFactory.swift` |
| Storage | Keychain `KeyValueStore` for the brain. TV token and pin go in the shared group (AfterFirstUnlock, or WhenUnlocked under "Require unlock"); gadget pin and key are app-private | `RemoteTVCore/.../Security/SecretStore.swift` |
| Project | XcodeGen spec (app + extension, local package, Gradle pre-build `embedAndSignAppleFrameworkForXcode`, framework search path), Info.plists (local network, Bonjour `_samsungmsf._tcp`, mic, speech, Bluetooth, ATS local networking), entitlements (App Group, keychain groups) | `project.yml`, `RemoteTV/`, `RemoteTVControls/` |

Reused from `ios/` (as ideas, rewritten, not edited): hold-repeat button, swipe/pointer pad, two-intent
control design, on-device speech service, keychain unlock-policy approach.

## How to build and run

See `mobile/iosApp/README.md`. In short: Xcode 26 + `brew install openjdk@17 xcodegen`, then
`cd mobile/iosApp && xcodegen generate && open RemoteTV.xcodeproj`, set the team, and build `RemoteTV`.
The pre-build step builds `Shared.framework` with Gradle. To try it without a TV, run `python -m sim
--port-base 18000` and set Settings › Developer › port base 18000, address 127.0.0.1.

## Tests and results (all without Xcode)

`mobile/iosApp/Tools/run_tests.sh --fm-live` (final run): **81 passed, 0 failed, typecheck OK**.

| Suite | What it proves | Result |
|---|---|---|
| Unit checks (RemoteTVCoreVerifier) | JSON, fingerprints, Samsung URL (same shape as the Python driver), quick-action mapping, rate caps, secret-access policy, BLE codec (incl. the firmware's own `info_json` shape), client-key generation, hello HMAC equal to Python `hmac`, tool specs and null-filling | pass |
| FM schema conversion | All 16 tool schemas convert to `GenerationSchema`; `GeneratedContent` → JSON | 16/16 |
| Samsung simulator integration (`python -m sim`, free ports) | REST probe (name, MAC). Quick path refuses without token. Allow → token + cert learned (TOFU = sim's DER SHA-256). Pinned key reaches the TV (mute toggled). Wrong pin → refused, no key delivered. Service sends 5 of 6 volume-ups (cap), sim volume +5, pin learned on first use. Play/pause alternation. Revoked token + deny → refused. Standby → "not reachable" in ~2 ms | 16/16 |
| Executor over TLS + SPKI pin (mock executor behind `Tools/exec_tls_proxy.py`, EC P-256 cert) | Pinned connect; `hello` ok with caps; `hid.key` answered; wrong pin refused (reports the actual pin); TOFU reports the SPKI pin equal to `openssl pkey -pubin -outform der \| shasum` | 6/6 |
| Apple FM live (this Mac's on-device model, real `SYSTEM_PROMPT`) | First-round tool choice | **7/8**, ~2.2–3.0 s each. Miss: "what's the weather tomorrow" → `get_state` (harmless; expected `ask_user`). "press up three times" gave `keys:[UP,UP,UP]` with `repeat:3`, which is 9 presses; the core's validator/risk policy should catch it |
| Typecheck (`Tools/typecheck.sh`) | Every app and extension source typechecks in Swift 6 strict concurrency against the macOS 26 SDK with a `Shared` stub, with zero warnings. Again at a macOS 15 floor (catches unguarded iOS 26 APIs), and again with `-D RTV_SWIFT_SOCKETS`. Plists lint. The XcodeGen spec generated a valid project (checked, then removed; the generated project is gitignored) | pass |

Before the first-round rule, the on-device model added steps after its first round: one run of
"open netflix" became `launch_app, power off, power on, launch_app`. The first-round rule fixed this.

## Toolchain installs

- `brew install xcodegen` (2.49.0), used to validate `project.yml`.
- Nothing else. Swift 6.2.4 from the Command Line Tools and the macOS 26.2 SDK (which includes
  FoundationModels, Speech, WidgetKit, AppIntents and CoreBluetooth) were already present. Xcode was not installed.

## Deferrals

- **Not compiled for iOS.** No Xcode, so neither the app nor `Shared.framework` for iOS was built. The
  `Shared` API was checked against a hand-written stub of the Kotlin/Native export (`Tools/SharedStub`):
  `description` → `description_`, enum entries in lowerCamelCase, `Int` → `Int32`, `Int?` → `KotlinInt?`,
  completion-handler suspend functions. The first Xcode build is the real check.
- iOS-only code under `#if os(iOS)` (AVAudioSession, UIKit haptics, `ControlCenter.reloadAllControls`,
  navigation/keyboard modifiers) was not typechecked; it is small and standard.
- Gadget key-pin enforcement on iOS needs the shared-core `RawSocketFactory` hook. Gadget `hello` auth
  (kid + HMAC) needs shared-core to read `gadget.kid/key.<host>`. Both requests are in NOTES.md, and the
  Swift sides are done.
- Demo mode (App Review, plan 7.5) is not wired. The 5-argument `RemoteBrain(..., driver: FakeTv())` makes it a small follow-up.
- The optional home-GPU "power mode" provider and AccessorySetupKit (nicer gadget picker) are not built.
- There is no XCTest target: the `RemoteTVCoreVerifier` executable plays that role on Command Line Tools.
- No app icon or asset catalog.

## Risks

1. **Swift/Kotlin export details** may differ from the stub (for example enum entry names, or how
   `JsonObject` is exported). Expect a short round of fixes on the first Xcode build, all in
   `SharedBridge.swift` and `AppleFoundationModel.swift`.
2. **Each new `BrainConfig` field breaks the iOS build** (no default arguments in ObjC export). A factory was requested from shared-core.
3. **Wake-on-LAN from iOS** needs Apple's multicast entitlement for broadcast. Requested unicast
   fallback from shared-core. Without it, power-on depends on the gadget (CEC/IR) or a cached ARP entry.
4. **Gadget pin is not enforced on iOS** until the socket hook lands. The KMP TLS path accepts any
   certificate on iOS today, and the gadget is a keystroke injector. Do not ship gadget support on iOS before then.
5. **Foundation Models quality**: 7/8 on a small sample on the Mac model. iPhone results and latency
   are unmeasured. Guardrails can refuse harmless requests ("press up three times" was refused once
   with a minimal prompt). Tier 1 runs first, so common commands never reach the model.
6. **Unverified platform behaviour [U]:** the Samsung Bonjour type `_samsungmsf._tcp`; which process
   runs a control's intent (the extension is assumed); keychain AfterFirstUnlock reads from a locked
   extension; `SpeechAnalyzer` asset download time; Samsung accepting a second client name/token from
   the extension (it reuses the app's client name, so the same token).
7. The KMP brain on iOS learns no TV certificate pin. The app pins the TV cert for the extension under
   its own key (`tv.cert_sha256.<host>`) after pairing, but the brain's own TV connection is unpinned on iOS.
