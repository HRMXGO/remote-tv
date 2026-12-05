# RemoteTV iOS App (Native SwiftUI)

Native SwiftUI iOS client for the RemoteTV Hub, built against Plan Section 7, Plan Section 8.2, and `docs/impl/HUB_API.md`.

## Architecture

```text
ios/
├── project.yml                      # XcodeGen spec generating RemoteTV.xcodeproj
├── RemoteTVKit/                     # Cross-platform SwiftPM package (iOS 18+ & macOS 15+)
│   ├── Package.swift
│   ├── Sources/RemoteTVKit/
│   │   ├── Protocol/                # ULID, HubModels, HubMessages (8.2 + HUB_API.md), PairingQR
│   │   ├── Security/                # CertificatePinning (leaf DER SHA-256), Keychain & App Group stores
│   │   ├── Transport/               # HubClockSync, HubHTTPClient, HubWebSocketClient, BonjourHubBrowser, QuickActionRunner
│   │   ├── Domain/                  # EarlyCommitMatcher, CuratedAppCatalog, TVSetupChecklist, DemoHubSession
│   │   └── State/                   # HubSessionProtocol, RemoteStore (@MainActor @Observable)
│   ├── Sources/RemoteTVKitVerifier/ # Command-Line-Tools-runnable verification executable
│   └── Tests/RemoteTVKitTests/      # Swift Testing suite (runs in Xcode / `swift test` with Xcode)
├── RemoteTVApp/                     # Native SwiftUI iOS 18+ App target
│   ├── Info.plist                   # Bonjour `_remotetv._tcp`, Local Network, Mic, Speech, Camera, ATS
│   ├── RemoteTVApp.entitlements     # App Group + isolated private & shared Keychain Access Groups
│   └── Sources/                     # App, Services (Speech, QR, Haptics), Views (Onboarding, Remote, Apps, Keyboard, Shortcuts, Activity, Settings, Connection Doctor, TV Checklist)
└── RemoteTVControlExtension/        # WidgetKit Control Center / Lock Screen / Action Button extension
    ├── Info.plist
    ├── RemoteTVControlExtension.entitlements
    └── Sources/                     # QuickActionIntent (.alwaysAllowed), LockedQuickActionIntent (.requiresLocalDeviceAuthentication), RemoteTVControlBundle
```

## Verify Core Package Right Now (No Xcode Needed)

macOS Command Line Tools (Swift 6.0+) can build and run the full `RemoteTVKit` verification suite immediately without Xcode:

```bash
cd ios/RemoteTVKit
swift run RemoteTVKitVerifier
```

This compiles `RemoteTVKit` in Swift 6 strict concurrency mode and exercises ULID generation/validation, QR URI parsing (`rtv://pair?...`), concrete `HUB_API.md` wire decoding/encoding, RFC SHA-256 base64url certificate pinning, RTT/2 hub clock synchronization, early-commit matching + 150 ms stability gate, Keychain unlock policy enforcement (fail-closed when locked), and end-to-end `RemoteStore` + `DemoHubSession` flows.

Syntax-check every iOS UI and extension file with Command Line Tools:

```bash
cd ios
find RemoteTVApp RemoteTVControlExtension RemoteTVKit/Tests -name "*.swift" -print0 \
  | xargs -0 -n1 swiftc -parse -swift-version 6
plutil -lint RemoteTVApp/Info.plist RemoteTVApp/RemoteTVApp.entitlements \
  RemoteTVControlExtension/Info.plist RemoteTVControlExtension/RemoteTVControlExtension.entitlements
```

## Build & Run on iPhone / Simulator (Once Xcode 16+ Is Installed)

### Requirements
- **Xcode 16.0+** with iOS 18.0+ SDK (or Xcode 26 for iOS 26 `SpeechAnalyzer` benchmarking)
- An Apple Developer Team (free personal team works for device testing; Keychain Sharing and App Groups require a signing team)
- Optional: [XcodeGen](https://github.com/yonaskolb/XcodeGen) (`brew install xcodegen`)

### Option A: Generate `RemoteTV.xcodeproj` with XcodeGen (Recommended)

```bash
brew install xcodegen
cd ios
xcodegen generate
open RemoteTV.xcodeproj
```

### Option B: Create the Xcode Project Manually (Without XcodeGen)

1. Open Xcode → **File → New → Project → iOS App**:
   - Product Name: `RemoteTVApp`, Interface: `SwiftUI`, Language: `Swift`, Minimum Deployments: `iOS 18.0`, Swift Language Version: `Swift 6`.
2. Add local Swift package: **File → Add Package Dependencies → Add Local…** → select `ios/RemoteTVKit` and link `RemoteTVKit` to `RemoteTVApp`.
3. Replace generated Swift sources with `ios/RemoteTVApp/Sources/`, point `INFOPLIST_FILE` to `RemoteTVApp/Info.plist`, and point `CODE_SIGN_ENTITLEMENTS` to `RemoteTVApp/RemoteTVApp.entitlements`.
4. Add Widget Extension target (**File → New → Target → Widget Extension** named `RemoteTVControlExtension`, uncheck Live Activity/Configuration App Intent boilerplate):
   - Link `RemoteTVKit` to `RemoteTVControlExtension`.
   - Replace sources with `ios/RemoteTVControlExtension/Sources/`, `Info.plist`, and `RemoteTVControlExtension.entitlements`.

### Signing & Capabilities Checklist

For **both** `RemoteTVApp` and `RemoteTVControlExtension`:
1. Select your **Development Team** under **Signing & Capabilities**.
2. If your bundle ID prefix differs from `com.remotetv`, update:
   - `PRODUCT_BUNDLE_IDENTIFIER` on both targets (`<prefix>.app` and `<prefix>.app.controls`)
   - App Group `group.com.remotetv.shared` in both `.entitlements` files and `RemoteTVSharedIdentifiers.appGroupID` in `RemoteTVKit/Sources/RemoteTVKit/Security/CredentialStore.swift`
   - Keychain Sharing group `$(AppIdentifierPrefix)group.com.remotetv.shared` (keep `$(AppIdentifierPrefix)$(PRODUCT_BUNDLE_IDENTIFIER)` **first** in `RemoteTVApp.entitlements` so full credentials stay isolated from the extension).
3. Ensure `AppIdentifierPrefix = $(AppIdentifierPrefix)` remains present in both `Info.plist` files so `KeychainCredentialStore` resolves your team prefix automatically at runtime.

### Running Swift Testing Suite in Xcode

Once Xcode is installed, you can also run the Swift Testing target directly:

```bash
cd ios/RemoteTVKit
swift test
```

Or open `RemoteTV.xcodeproj` and press **Cmd + U**.

## Connecting to the Hub

### Against a Live Hub (TLS on Port 8443 — Default)
1. Start the hub with `--pair` (or press the hub button).
2. Launch **RemoteTV** on your iPhone (accept the Local Network prompt first so Lock Screen controls inherit permission).
3. Tap **Scan Hub QR Code** to scan `rtv://pair?h=...&a=...&p=8443&c=...&s=...` — the app pins the hub's leaf certificate SHA-256 (`cert_sha256`) before sending the pairing secret.
4. Or select a Bonjour-discovered `_remotetv._tcp` hub and enter the 8-character human code (e.g. `K7QM-3XPD`).

### Against a Local Dev Hub (`--fake-tv --no-tls --pair`)
1. Run the hub on your Mac:
   ```bash
   cd hub && .venv/bin/python -m remotetv --config ../hub/config.example.toml --fake-tv --no-tls --pair
   ```
2. In the iOS app's **Pair by Address & Code** section, expand **Advanced Connection Options**, turn **Use TLS** off, enter your Mac's LAN IP (or `127.0.0.1` in iOS Simulator), enter the 8-character pairing code printed by the hub, and tap **Pair Phone**.

### Offline Preview / App Review (Demo Mode)
Tap **Try Demo Mode (Simulated TV)** on the onboarding screen to test buttons, volume slider, undo, loudness-guard confirmation prompts, app grid, search-to-keyboard prefill, and activity feed without running a hub.

## Security & Privacy Notes

- **Two-tier credentials:** `full_credential` is stored `kSecAttrAccessibleWhenUnlockedThisDeviceOnly` in the app's private keychain group; `quick_credential` + `cert_sha256` live in the shared keychain group so Control Center / Lock Screen controls can call `POST /v1/quick` without opening the app.
- **Unlock policy:** Enabling **Require Unlock for Control Center & Lock Screen** re-stores `quick_credential` as `WhenUnlockedThisDeviceOnly` and calls `ControlCenter.shared.reloadControls(ofKind:)`.
- **No Siri `AppShortcutsProvider`:** Intentionally omitted per Plan 7.3 and 9.7 so voice requests respect Local-only mode.
- **No cookies / no `Origin` header:** Ephemeral `URLSession` with `httpShouldSetCookies = false` and `Authorization: Bearer` headers only.
- **ATS & Spike S7 note:** Both `Info.plist` files declare `NSAllowsLocalNetworking = true`. When running Spike S7 on real iOS hardware, verify Apple's ATS behavior for self-signed TLS certs addressed by raw IP literals in both the main app and the WidgetKit extension process.
