# Remote TV: Android app (`mobile/androidApp`)

Jetpack Compose shell around the shared Kotlin brain (`:shared`, see `docs/impl2/SHARED_API.md`).
The phone is the brain: it talks to the Samsung TV over Wi-Fi and to the optional gadget over TLS.

## Build

```bash
brew install openjdk@17 && brew install --cask android-commandlinetools
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
sdkmanager "platform-tools" "platforms;android-36" "build-tools;37.0.0"
cd mobile
./gradlew :androidApp:assembleDebug        # -> androidApp/build/outputs/apk/debug/androidApp-debug.apk
./gradlew :androidApp:testDebugUnitTest    # JVM tests, incl. the Python simulator (needs hub/.venv)
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

## What is where

| Path | What |
|---|---|
| `brain/BrainHolder.kt` | One `RemoteBrain` per process (activity + tiles), secure store, model chain |
| `brain/KeystoreStore.kt` | `KeyValueStore` with AES-GCM under an Android Keystore key (TV token, gadget pin, model token) |
| `brain/AppSettings.kt` | Non-secret settings and the mapping to `BrainConfig` |
| `ai/GeminiNanoModel.kt` | Chain step 1: Gemini Nano via ML Kit GenAI Prompt API (AICore), JSON output |
| `ai/LiteRtModel.kt`, `ai/ModelDownloader.kt` | Chain step 2: LiteRT-LM model, downloaded on first use with consent |
| `ai/JsonPrompt.kt` | Prompt for JSON-output models (tools JSON + shared instructions + repair turn) |
| `speech/HoldToTalk.kt` | On-device `SpeechRecognizer` (Android 12+), partials while held, final on release |
| `discovery/TvDiscovery.kt` | SSDP search for Samsung TVs + `GET :8001/api/v2/` (name, model, Wi-Fi MAC for WoL) |
| `ui/*` | Remote, pairing and settings screens; ready-gated controls + fast offline Turn on TV, D-pad, swipe pad, keyboard sheet, outcome feed |
| `tile/TileServices.kt` | Quick Settings tiles: TV play/pause, TV mute (saved-only connect, authenticated + host-matched click gating) |

## Instant startup, ready gating and wake

- `MainActivity.onCreate()` starts the saved-only TV connection (`RemoteBrain.startSaved()`) before Compose mounts; `onStart()` runs foreground recovery (`RemoteBrain.resumeSaved()`) reusing healthy sessions with WebSocket keepalive pings and bounded liveness checks.
- Saved-only startup and background relinking require stored credentials under lock and never raise an Allow prompt; explicit pairing runs only from the Pairing screen.
- Full remote controls render and dispatch only while the TV session is authenticated (`LinkState.CONNECTED`). While connecting or offline (including dropped/degraded sessions), the app shows a lightweight **Turn on TV** action with immediate Pairing and Settings access.
- Disconnected **Turn on TV** (`RemoteBrain.wakeTv()`) coalesces rapid taps, fires the saved-target Wake-on-LAN burst before REST/UPnP/catalog/WS waits, never follows WoL with a racing power toggle, and keeps relinking automatically through slow TV boots.
- Debug builds log redacted monotonic startup/wake milestones under logcat tag `RtvTiming` (`config_loaded`, `start_requested`, `connect_started`, `authenticated`, `reused_session`, `first_ready_frame`, `wake_tap`, `wake_first_packet`, `wake_verified`, `wake_ready`) without logging tokens, hosts, MACs or typed text.

## Against the simulator

Run `hub/.venv/bin/python -m sim --port-base 29500` on the Mac. In the emulator the Mac is `10.0.2.2`:
TV address `10.0.2.2`, Settings → Advanced: REST 29501, WS 29502, UPnP 29697 (wss stays on).
