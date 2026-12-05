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
| `ui/*` | Remote, pairing and settings screens; D-pad, swipe pad, keyboard sheet, outcome feed |
| `tile/TileServices.kt` | Quick Settings tiles: TV play/pause, TV mute |

## Against the simulator

Run `hub/.venv/bin/python -m sim --port-base 29500` on the Mac. In the emulator the Mac is `10.0.2.2`:
TV address `10.0.2.2`, Settings → Advanced: REST 29501, WS 29502, UPnP 29697 (wss stays on).
