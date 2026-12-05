# RemoteTV for iPhone (phone brain)

SwiftUI app for the "phone brain + TV gadget" product (docs/plans/ADDENDUM_01_phone_brain_gadget.md).
The brain is the Kotlin Multiplatform module `mobile/shared`, imported as the framework `Shared`
(`import Shared`, API in docs/impl2/SHARED_API.md). This folder holds only what is iOS-specific: UI,
speech, the Apple Foundation Models `LocalModel`, gadget Bluetooth setup, the Control Center controls,
and secure storage.

```text
mobile/iosApp/
├── project.yml                 XcodeGen spec → RemoteTV.xcodeproj (app + Control Center extension)
├── RemoteTV/                   App target (iOS 18+; Apple Intelligence features on iOS 26+)
│   ├── Info.plist, RemoteTV.entitlements
│   └── Sources/
│       ├── App/                @main, root tabs, confirmation sheet
│       ├── Brain/              SharedBridge (the only Kotlin-facing file), BrainController (@Observable),
│       │                       Swift value models, SwiftRawSocketFactory (behind -D RTV_SWIFT_SOCKETS)
│       ├── AI/                 AppleFoundationModel: LocalModel on Foundation Models tool calling
│       ├── Speech/             SpeechAnalyzer (iOS 26) / SFSpeechRecognizer, on device only
│       ├── Gadget/             CoreBluetooth provisioning of the ESP32-S3 gadget
│       └── Views/              Onboarding, Remote (D-pad, swipe/pointer pad, volume, talk, NL box),
│                               Apps, Keyboard, Activity (outcome feed), Settings
├── RemoteTVControls/           WidgetKit extension: Control Center / Lock Screen / Action button controls
├── RemoteTVCore/               Swift package with no KMP dependency (builds and tests on Command Line Tools):
│                               FM planner + JSON-Schema→GenerationSchema, Samsung quick-key sender,
│                               keychain store, TV discovery/probe, gadget BLE codec + HMAC, NW TLS socket with SPKI pin
└── Tools/
    ├── run_tests.sh            everything testable without Xcode (simulator, mock executor, typecheck)
    ├── typecheck.sh            typechecks app + extension against the macOS 26 SDK and a Shared stub
    ├── SharedStub/Shared.swift Swift mirror of the KMP framework's Objective-C export (typecheck only)
    └── exec_tls_proxy.py       TLS front for the mock executor (stands in for the gadget's TLS port)
```

## Build and run (needs Xcode 26)

1. Install Xcode 26 (iOS 26 SDK; FoundationModels and SpeechAnalyzer need it) and a JDK 17 for Gradle:
   ```bash
   brew install openjdk@17 xcodegen
   ```
2. Generate the project:
   ```bash
   cd mobile/iosApp && xcodegen generate
   open RemoteTV.xcodeproj
   ```
3. In Xcode › Signing & Capabilities set your team on both targets. Both targets use the App Group
   `group.app.remotetv.phone` and the keychain groups `app.remotetv.phone` and `app.remotetv.phone.shared`;
   change the identifiers in `project.yml`, both `.entitlements` files and `RemoteTVCore/Sources/RemoteTVCore/Support/AppGroup.swift` together.
4. Build the `RemoteTV` scheme. A pre-build script runs `./gradlew :shared:embedAndSignAppleFrameworkForXcode`
   in `mobile/`, which builds `Shared.framework` (static) for the selected SDK and architecture into
   `mobile/shared/build/xcode-frameworks/$(CONFIGURATION)/$(SDK_NAME)`. The first build downloads
   Gradle and Kotlin/Native (several minutes). It sets `JAVA_HOME` to `/opt/homebrew/opt/openjdk@17` when unset.
5. Run on an iPhone on the TV's Wi-Fi. On first run: find the TV (Bonjour or address), set two TV
   settings, answer the soundbar question, press Allow on the TV, then optionally set up the gadget.

### Without a TV (iOS Simulator + Python simulator)

```bash
hub/.venv/bin/python -m sim --port-base 18000          # on the Mac
```
In the app: Settings › Developer › "Simulator port base" = `18000` (REST 18001, WebSocket 18002,
UPnP 18197), then Change TV › address `127.0.0.1`, then Pair again. The simulator's Allow is automatic.

### Turning on the gadget TLS pin fix

ktor-network-tls on iOS exposes no peer certificate, so the KMP core cannot check the gadget's key pin
on iOS (SHARED_API.md "Known iOS limits"). `RemoteTVCore.NWRawSocket` does it on Network.framework and
is tested. When shared-core ships the `RawSocketFactory` hook requested in docs/impl2/NOTES.md, add
`-D RTV_SWIFT_SOCKETS` to the app target's "Other Swift Flags".

### Wake-on-LAN

Broadcast UDP from an iOS app needs the `com.apple.developer.networking.multicast` entitlement, which
Apple grants on request. Until then "turn on the TV" relies on what the core can send unicast (and on
the gadget's CEC/IR when present). Add the entitlement to `RemoteTV.entitlements` once granted.

## Test without Xcode

```bash
cd mobile/iosApp
Tools/run_tests.sh             # verifier + simulator + mock executor over TLS + typecheck
Tools/run_tests.sh --fm-live   # also measures Apple Foundation Models on this Mac (macOS 26 with Apple Intelligence)
Tools/typecheck.sh             # typecheck only
```

`run_tests.sh` starts `python -m sim` and `python -m remotetv_exec --mock` on free loopback ports,
puts a throw-away TLS certificate in front of the executor, and stops everything at exit.

## Design notes

- **Kotlin boundary.** Only `Brain/SharedBridge.swift`, `AI/AppleFoundationModel.swift` and
  `Brain/SwiftRawSocketFactory.swift` import `Shared`. Kotlin objects become Swift value types at the
  boundary; suspend functions are called through their completion-handler form on the main actor;
  `watch*` callbacks (fired on the brain's dispatcher) are converted and then hop to the main actor.
  `BrainConfigFactory` passes every `BrainConfig` field because Kotlin/Native exports no default
  arguments; it is the one place to update when shared-core adds a field.
- **Apple Foundation Models.** The brain's 8.3 tools arrive as JSON Schema; `JSONSchemaConverter` turns
  each into a `GenerationSchema` (enums, ranges, nullable, anyOf), so guided generation enforces the
  types. Each tool only records its call. The plan is the model's first tool-call round, read from the
  session transcript; later rounds repeated or invented steps on the on-device model. `ask_user` stands
  alone, and a `get_state` preamble is dropped. The brain then validates and risk-checks the plan like
  any model's. Guardrail refusals and timeouts fall through to the next model (Tier 1 has already run).
- **Control Center.** The extension does not link the KMP framework. It sends one key over the TV's
  WebSocket with `SamsungQuickRemote` (token and TV certificate pin from the shared keychain group, a
  closed action list, 30 actions/min and 5 volume-up/min caps). "Require unlock" re-stores the token
  as WhenUnlocked and offers a second control kind with `.requiresLocalDeviceAuthentication` (plan 7.3).
  The app pins the TV certificate right after pairing by connecting once the way the extension will.
- **Speech.** iOS 26 uses `SpeechAnalyzer` + `SpeechTranscriber` (assets installed on first use);
  older iOS uses `SFSpeechRecognizer` with `requiresOnDeviceRecognition`. With no on-device
  recognition for the locale, voice is refused rather than sent to a server.
- **Gadget setup.** Bluetooth LE in the gadget's button window: read `info` (identity, SPKI pin, caps),
  write this phone's own client key (`key`, HMAC auth for `hello`), write Wi-Fi, wait for `status`
  `connected`, then `pairGadget(ip, port, pin)`. UUIDs and payloads: `RemoteTVCore/Sources/RemoteTVCore/Gadget/GadgetBLEProtocol.swift`.
