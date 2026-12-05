# Remote TV: iOS app and UX audit

Domain audit 3 of 5. Desk research only.

**Evidence legend.** **[V]** = confirmed in a cited source read during this audit. **[U]** = unverified; must be settled in the Phase 0 spike or by reading Apple's reference pages.

## 1. Scope

The iPhone app: voice and keyboard input, quick controls and trackpad, speech-to-text options, discovery and transport to the hub, the local-network permission model, system integrations, and whether an app-only product is feasible on iOS.

## 2. Sources consulted

| # | Source | Used for |
|---|---|---|
| I1 | Apple TN3179, Understanding local network privacy (revised 2026-10-06), https://developer.apple.com/documentation/technotes/tn3179-understanding-local-network-privacy | Permission model. Full text read on a second attempt during the second-audit gate; section 3.3 was updated then |
| I2 | Apple, How to use multicast networking in your app, https://developer.apple.com/news/?id=0oi77447 ; forum guidance https://developer.apple.com/forums/thread/663271 | Multicast/broadcast entitlement |
| I3 | Apple WWDC25 session 277 (SpeechAnalyzer), https://developer.apple.com/videos/play/wwdc2025/277/ | New on-device speech API |
| I4 | Apple developer forum threads on SpeechTranscriber latency, https://developer.apple.com/forums/thread/794720 , https://developer.apple.com/forums/thread/795924 | Field reports of slow finalization |
| I5 | Third-party comparison of SpeechAnalyzer and SFSpeechRecognizer, https://blakecrosley.com/blog/speech-framework-vs-sfspeechrecognizer | Contextual strings (sources conflict) |
| I6 | Apple Foundation Models docs, https://developer.apple.com/documentation/foundationmodels ; WWDC25 session 286 | On-device LLM with tool calling |
| I7 | MacRumors 2019, https://www.macrumors.com/2019/05/16/airplay-2-tv-app-samsung-tv/ | Samsung: AirPlay 2 yes, HomeKit no (dated) |
| I8 | Home Assistant `samsungtv` docs (see Samsung audit) | Subnet limit that also binds an app-direct design |

## 3. State of the art and constraints

### 3.1 Speech-to-text on iPhone

| Option | Where it runs | Notes |
|---|---|---|
| `SpeechAnalyzer` + `SpeechTranscriber` (iOS 26+) | On device | Apple: the new model is "both faster and more flexible" than the one behind `SFSpeechRecognizer` [V] I3. Forum reports: about 2.1 s to finalize in one pipeline, and a 14 s outlier on a beta [V as reports] I4. Contextual biasing support is disputed between sources [U] I5 |
| `SFSpeechRecognizer` (iOS 10+; on-device option since iOS 13) | On device or Apple servers | Supports `contextualStrings` for vocabulary such as app names [U, long-standing API] |
| On-device Whisper via a third-party package | On device | Larger download, more control [U] |
| Stream audio to the owner's server | LAN | Keeps audio in the home; needs a server; see AI audit |

Consequences: speech finalization time is the largest unknown in the voice latency budget and must be measured on the owner's phone. Proper nouns (app names, show titles) are the main accuracy risk; the design should not depend on the recognizer getting them right.

### 3.2 Endpointing

Automatic end-of-speech detection adds a silence wait of several hundred milliseconds [U]. **Hold-to-talk** gives an explicit end of speech at finger release and removes that wait. Tap-to-talk with automatic stop is the hands-free alternative.

### 3.3 Local network on iOS

All items below are [V] from TN3179 (I1) unless marked.

- The first local-network operation triggers a one-time system alert. The app declares `NSLocalNetworkUsageDescription`, and the Bonjour service types it browses in `NSBonjourServices`.
- Outgoing TCP, UDP unicast, Bonjour browse/resolve and `.local` name resolution all need the Local Network privilege. Unicast does **not** need the multicast entitlement.
- "To send or receive multicast or broadcast traffic, sign your app with the `com.apple.developer.networking.multicast` entitlement." This is restricted and granted by Apple on request (I2). Browsing for declared Bonjour service types does not need it; browsing arbitrary or all service types does.
- There is no API to read the permission state. Denial is detected indirectly: `NWBrowser` waits with `kDNSServiceErr_PolicyDenied`; `NWConnection` waits with unsatisfied reason `localNetworkDenied` and retries automatically if the user later grants access.
- The system may deny an operation before the user has answered the alert; use APIs that wait for connectivity.
- App extensions share the container app's privilege. A background operation while the privilege is still undetermined is denied **without** showing the alert. Consequence: the main app must trigger and settle the permission in the foreground during onboarding before any widget, Siri phrase or Shortcut can work.
- VPN interfaces are not "local network" in this model, which matters for any later remote-access design.
- AccessorySetupKit and DeviceDiscoveryUI do not require the Local Network privilege. They are candidates for dongle setup later.
- The simulator does not enforce any of this; test on a device.
- App Transport Security has a local-networking exception; a self-signed hub certificate still needs custom trust evaluation (pinning) [U].

### 3.4 App-only feasibility on iOS (no hub)

| Need | App-only on iOS | Verdict |
|---|---|---|
| Keys, app launch, text over Samsung WebSocket | Unicast TLS to the TV with custom trust | Feasible [U]; many store apps do this |
| Discover the TV | Bonjour only, unless the multicast entitlement is granted (SSDP is multicast) | Feasible if the TV advertises a Bonjour service [U] |
| Wake-on-LAN | Broadcast packet needs the restricted entitlement | Blocked until Apple approves [V] I2 |
| CEC, IR, USB HID | Impossible from a phone. iOS does not let apps act as a Bluetooth HID keyboard [U] | Not available |
| Shared household state, automation when the phone is away | None | Not available |
| Same subnet as TV | Phone on guest Wi-Fi fails [V] I8 | Constraint |

An app-only product is feasible for a useful subset, but power-on is exactly where it is weakest.

### 3.5 System integration surfaces

App Intents and App Shortcuts (Siri phrases, Shortcuts, Spotlight), the Action Button, Control Center controls (iOS 18+), Lock Screen widgets and Live Activities [U, standard platform features]. These make common commands reachable without opening the app. Whether an intent running in the background can open a local-network connection quickly enough is [U]. Hijacking the hardware volume buttons to drive TV volume is not sanctioned by Apple [U].

The Foundation Models framework (iOS 26, Apple Intelligence devices) offers an on-device model with tool calling and constrained generation [V] I6. Forum reports of tool-calling regressions exist [V as reports]. It is a candidate for an offline tier, not a baseline.

### 3.6 Samsung and Apple ecosystem facts

Samsung TVs support AirPlay 2 but did not join HomeKit, so they do not appear in the Home app or the system TV remote [V for 2019, U for current models] I7. There is no Apple-provided remote path to build on.

## 4. Required design elements

1. **Remote screen** as the home screen: a large hold-to-talk control, a text command field, quick controls (power, volume, mute, home, back, D-pad, play/pause), an app grid, and a trackpad surface.
2. **Three input lanes with different latency paths:** direct controls (no language processing), typed or spoken commands (router on the hub), and **keyboard passthrough** that opens automatically when the TV reports a focused text field.
3. **Live transcript** while speaking and an "understood as" line showing the action taken, so errors are visible and correctable.
4. **Activity log** with per-step outcome, undo where meaningful, and "that didn't work" capture.
5. **Hub discovery** by Bonjour with a declared service type; manual IP entry as fallback.
6. **One persistent secure WebSocket** to the hub while the app is in the foreground; fast reconnect on return.
7. **Pairing by QR code** scanned with the camera; pinned hub certificate; credential in the Keychain.
8. **Speech engine abstraction** so the engine can change without touching the UI: Apple on-device by default, alternatives selectable.
9. **Vocabulary repair after recognition**: fuzzy and phonetic matching of app and input names happens in the command router, not in the recognizer.
10. **Permission onboarding**: microphone, speech recognition, local network, camera (for QR), each requested in context with a plain-language reason and a recovery path if denied.
11. **Optimistic UI and haptics** on every press; reconcile with state events.
12. **TV settings walkthrough** during onboarding, with model-year specific paths (see Samsung audit).
13. **Accessibility**: VoiceOver labels, Dynamic Type, large targets, one-handed layout.

## 5. First-degree consequences

- The app is a thin client. It does speech-to-text and UI; the hub does understanding and control. This keeps one implementation of the command logic.
- Hold-to-talk makes voice latency mostly a function of recognizer finalization plus the hub's work.
- The local-network alert is a hard gate. If the user denies it, nothing works, and the app cannot read the state directly. The onboarding must detect and explain this.

## 6. Second-degree consequences

- **Compatibility:** choosing iOS 26 as the minimum simplifies speech and enables the on-device model, but excludes older phones. Choosing iOS 17 or 18 means maintaining two speech paths.
- **Performance:** a cold app launch plus reconnect can dominate the experience for a quick "pause". Widgets, Control Center controls and the Action Button reduce this but run under tighter time and network limits.
- **Security:** the phone holds a hub credential. Losing an unlocked phone means losing control of the TV; the hub needs a "revoke device" function.
- **Privacy:** on-device speech keeps audio on the phone. Any server-side or cloud speech option must be opt-in and labelled.
- **Failure modes:** phone on cellular or a guest network; VPN capturing local traffic; hub IP change; permission revoked later in Settings; microphone in use by a call; noisy room.
- **Support:** "it can't find my hub" will be the top support issue. A built-in connection doctor (permission, Wi-Fi name, hub reachability, TV reachability) pays for itself.
- **Rollout:** App Store review will ask why local network, microphone and speech access are needed; purpose strings and a demo mode (simulated TV) help.

## 7. Open decisions

| ID | Decision | Options | Needed to decide |
|---|---|---|---|
| IOS-1 | Minimum iOS version | 26 only; 18+; 17+ | Owner's devices; speech latency measurements on each API |
| IOS-2 | Default speech engine | Apple on-device; server on the owner's LAN; on-device Whisper | Latency and proper-noun accuracy from the spike |
| IOS-3 | Talk interaction default | Hold-to-talk; tap-to-talk with auto stop | Owner preference; latency data |
| IOS-4 | Spoken replies | Silent with visual confirmation; optional speech | Owner preference |
| IOS-5 | Request Apple's multicast entitlement | Yes (enables phone-sent WoL and SSDP); no | Whether an app-direct mode is pursued |
| IOS-6 | Languages at launch | English only; English and Spanish; more | Owner's household |
| IOS-7 | Which system surfaces ship first | Siri phrases; Action Button; Control Center; widgets | Background networking test results |
| IOS-8 | UI framework and architecture | SwiftUI with an observable store (recommended) | None blocking |

## 8. Recommended tests and diagnostics

**Feasibility spike S5 (speech latency), on the owner's iPhone, no hub needed:**

1. Build a throwaway test harness that records 30 fixed utterances (10 short commands, 10 with app names, 10 longer requests) through each candidate engine.
2. Measure, per utterance: time from end of speech to final text; time to the last stable partial; word accuracy; whether app names and numbers are correct.
3. Repeat in a quiet room and with TV audio playing.
4. Pass criterion for the default engine: median end-of-speech to final text of 300 ms or less and 95th percentile of 700 ms or less for short commands. If no engine passes, the plan must rely on stable partials or a server engine.

**Other tests:**

- Reconnect time to the hub after app foreground: target 300 ms or less at the 95th percentile.
- Local-network permission denied, then granted in Settings: the app recovers without reinstall.
- Bonjour discovery across common home routers and mesh systems; behaviour with a VPN active.
- An App Intent run from the Lock Screen: time to command sent.
- Accessibility pass with VoiceOver.

**Diagnostics in the app:** connection doctor; a latency overlay (developer setting) showing each stage's time; export of a redacted diagnostic bundle.
