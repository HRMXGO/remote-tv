# Report: `android` lane (brief 2)

Lane paths: `mobile/androidApp/` (new), plus one appended line `include(":androidApp")` in
`mobile/settings.gradle.kts`. Notes to other lanes are appended to `docs/impl2/NOTES.md` (section "android").
No other files were touched. No git commits.

## 1. What works

A Jetpack Compose app (`app.remotetv.android`, minSdk 31, target/compile 36) that is a thin shell around the
shared brain (`:shared`, `RemoteBrain`, SHARED_API v1.1). Everything below was run on an Android 16 (API 36)
arm64 emulator against the Python simulator and the mock executor, not just compiled.

| Feature | State | How verified |
|---|---|---|
| **TV pairing, Allow-prompt flow** | Works | Emulator + sim in `--pairing manual`: the app connected, the sim held one pending prompt, `POST /_sim/allow` → app shows "TV on · vol …". The token is stored encrypted (Android Keystore AES-GCM) and survived an app reinstall (reconnected without a second prompt). |
| TV discovery | Built; parsers unit-tested | SSDP M-SEARCH for `urn:samsung.com:device:RemoteControlReceiver:1` + `GET :8001/api/v2/` (name, model, Wi-Fi MAC for WoL). Manual IP entry as fallback. Not runnable on the emulator's NAT. |
| **Gadget pairing** | Works (manual address + SPKI SHA-256 pin, or trust-on-first-use) | Emulator → TLS bridge → Python mock executor: "gadget connected" with the pin enforced. |
| **Remote screen** | Works | Power, Home, Back, Play/pause, keyboard; D-pad with OK; **press-and-hold** (1.5 s hold on Up → 6 × KEY_UP via keyDown/keyHold/keyUp); volume as **slider + number** when the output allows absolute volume, otherwise − / mute / + with hold-repeat; input chips (labels from settings, e.g. "PlayStation" → HDMI1) + "Source list"; **app grid** from the TV's catalog (launch verified: "YouTube is open", Done). |
| **Swipe pad** | Works | Swipe mode: swipe right/up + tap → `KEY_RIGHT, KEY_UP, KEY_ENTER` in the sim log; haptic tick per key; two-finger tap = Back (unit-tested; adb can't inject two fingers). **Pointer mode** appears only when the gadget reports a mouse; drag → HID mouse reports through the executor, tap → click (`01000000` / `00000000`). |
| **Keyboard to the TV** | Works | Bottom sheet, auto-focused; whole-field text debounced 50 ms (v4 6.9): sim `text_field` = "lofi beats" while typing, Enter → `submitted: ["lofi beats"]`. "Hide text" masks the phone field (see 5.3). |
| **NL box** | Works | "open Netflix" → Tier 1 ("fast path"), Done, verified by app status. |
| **Outcome feed** | Works | Done / Sent / Toggled / Failed / Can't do that / Needs your OK / Cancelled, per v4 3.4 ("Done" only when verified); detail line; per-step lines for multi-step plans; "Didn't work? Tap to edit and resend"; tapping an NL line puts its text back in the box. Successful plain button presses stay out of the feed. |
| Confirmation prompts | Wired | `brain.prompts` → dialog with the options → `answer()`; auto-cancel after 30 s (v4 3.4). Compatible with v1.1 semantics (request stays suspended while asking). |
| **Hold-to-talk** | Works up to the recognizer | `SpeechRecognizer.createOnDeviceSpeechRecognizer` (Android 12+) with partials while held, final on release → `brain.request()`. On the emulator the on-device engine (SODA) started and reported "language pack missing"; the app then calls `triggerModelDownload()` (API 33+), and the system showed "Download English (US) update (62 MB)". Network recognition is **off by default** (Settings switch). No real speech could be fed to the emulator. |
| **Quick Settings tiles** | Work | "TV play/pause" and "TV mute" tiles: `cmd statusbar click-tile` → `KEY_MUTE` (sim muted = true, tile shows active) and `KEY_PAUSE`. They share the process-wide brain with the activity. |
| **LocalModel chain** | Built; LiteRT-LM proven on-device; Gemini Nano status-checked only | 1) `GeminiNanoModel`: ML Kit GenAI Prompt API 1.0.0-beta5 (`Generation.getClient()`, `checkStatus`, `download()`, greedy, 256 tokens max output, system instruction when supported). On the emulator it reports "unavailable" (no AICore), so the chain skipped it without error. 2) `LiteRtModel`: LiteRT-LM 0.20.1, CPU backend, model downloaded on first use **only after a consent dialog** (resumable, `noBackupFilesDir`, optional access token for gated models), engine pre-warmed at start. With a 343 MB Qwen3-0.6B file pushed into place: engine ready in 1.2–1.4 s, a full reply in 13 s on the emulator CPU. 3) Tier 1 only: always runs first inside the brain. |
| Settings | Works | AI chain status + "Prepare Gemini Nano", model download/pause/delete, **"Test the models"** (one fixed request through each model outside the brain's 8 s cap, shows latency and raw reply; nothing reaches the TV), voice engine, TV-speakers switch, input labels, advanced ports/TLS for test rigs. |

Security and privacy: TV token, gadget pin and model token are encrypted with a non-exportable Keystore key.
Backups and device transfer are excluded (`allowBackup=false` + `data_extraction_rules.xml`). Speech and models
run on the phone. The only network calls besides the TV and gadget are the consented model download and,
if the user starts it, the system's own Nano and speech-pack downloads.

## 2. How to build and run

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
cd mobile
./gradlew :androidApp:assembleDebug          # APK: androidApp/build/outputs/apk/debug/androidApp-debug.apk
./gradlew :androidApp:testDebugUnitTest      # 32 JVM tests, incl. 6 against the Python simulator
./gradlew :androidApp:lintDebug              # 0 errors
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

Against the simulator from the emulator: run `hub/.venv/bin/python -m sim --port-base 29500` on the Mac, then in
the app use TV address `10.0.2.2` and Settings → Advanced ports 29501 / 29502 / 29697 (wss on).
Details: `mobile/androidApp/README.md`.

Debug APK: about 122 MB (unminified Compose icons dex + LiteRT native libraries; ABIs limited to arm64-v8a and
x86_64). A release build with R8 will be far smaller (not set up tonight, see 5).

## 3. Tests and results

`./gradlew :androidApp:testDebugUnitTest --rerun-tasks`: **32 tests, 0 failures, 0 skipped.**

| Suite | Tests | What |
|---|---|---|
| `AppBrainSimTest` | 6 | The real `RemoteBrain` built from `AppSettings.toBrainConfig()` against the Python sim over **wss** with the Allow flow: pairing and token under `tv.token.<host>`; volume key moves the sim; "open Netflix" goes Tier 1 without calling the model; a scripted `LocalModel` returning fenced JSON is validated and run (sim volume 10 → 17); an **unsafe model plan (press KEY_ENTER ×3 unasked) never reaches the TV**; prose-only model output fails safely. Uses its own ports (29000–29900). |
| `JsonPromptTest` | 4 | Compact tool signatures for all 16 tools; the shared full-schema suffix is stripped; the tool block stays under 4,500 chars; repair turn text. |
| `SwipeClassifierTest` | 10 | Tap = OK, two-finger tap = Back, four directions, diagonal and two-finger swipes ignored, long press ignored. |
| `OutcomeLabelsTest` | 5 | Done only when verified, Toggled for toggles, "Didn't work?" on unverified, feed filtering, tier labels. |
| `TvDiscoveryTest` | 4 | SSDP answer parsing (Samsung vs other devices), M-SEARCH format, `/api/v2/` parsing. |
| `AppSettingsTest` | 3 | Input-label parsing, pin normalisation, `BrainConfig` mapping. |

Emulator session (manual, `sim --pairing manual` + mock executor `--mock-sim` + TLS bridge): every row marked
"Works" in section 1. Bugs found and fixed there:

- System Back left the app from Pairing and Settings (fixed with `BackHandler`).
- The status line showed an app ID instead of its name.
- The keyboard sheet wasn't auto-focused.
- A speech error was wiped on release.
- **Prompt overflow:** 4,106 tokens against a 4,096 window. The full schema was duplicated, and the shared core already inlines it, so the adapter now uses compact signatures.
- LiteRT kept running after the brain gave up (now `cancelProcess()` on cancellation).
- No output cap (now 256 tokens, greedy decoding, thinking off).

Lint: 0 errors. The 12 warnings are newer-library-version notices, KTX style, and the intentional cleartext
config (the TV's REST and UPnP are plain HTTP on the LAN).

## 4. Toolchain installs (exact)

```bash
brew install openjdk@17 gradle
brew install --cask android-commandlinetools
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-36" "build-tools;37.0.0"
# emulator smoke test only:
sdkmanager "emulator" "system-images;android-36;google_apis;arm64-v8a"
ANDROID_AVD_HOME=<scratch>/avd avdmanager create avd -n rtv36 -k "system-images;android-36;google_apis;arm64-v8a"
```

Gradle runs through the shared-core wrapper (8.14.3) with the root plugin versions (Kotlin 2.2.0, AGP 8.11.1). The
brew `gradle` (9.9.3) is not needed. The AVD lives in the session scratchpad and the emulator was shut down.

## 5. Deferrals and risks

1. **Gemini Nano is unverified on hardware.** No Nano-capable phone tonight, and the emulator has no AICore.
   API calls were checked against the beta5 class files and compile; status checking ran without error. The
   ML Kit Prompt API is beta. Beta5 also exposes native function calling (`setTools`/`FunctionCallPart`), which could
   replace JSON text later. Its input limit is about 4k tokens; the compact prompt is sized for that.
2. **Small-model quality and latency.** LiteRT-LM is proven to load and answer on-device. But the test model
   (Qwen3-0.6B) echoed its input instead of planning, and 13 s on the emulator is far over the brain's 8 s
   `PLAN_TIMEOUT_MS`. The default download is Qwen2.5-1.5B-Instruct q8 (1.6 GB, ungated, Apache-2.0). Gemma 3 1B
   int4 is gated on Hugging Face (needs a token, supported in Settings). Real phones need a measurement with
   "Test the models" against the v4 6.10 gate before relying on step 2. GPU/NPU backends are not tried
   (CPU only). Prompt construction lives in `JsonPrompt`.
3. **Kotlin metadata skew.** LiteRT-LM 0.20.1 and ML Kit GenAI beta5 ship Kotlin 2.4 metadata (LiteRT-LM even has
   Java 25 bytecode). With the repo's Kotlin 2.2 the app needs `-Xskip-metadata-version-check`, and Gradle lifts
   kotlin-stdlib to 2.4.0. It builds, dexes (classes confirmed in the APK) and runs on the emulator. A root bump to
   Kotlin ≥ 2.3 would make this clean (shared-core's call; noted in NOTES.md).
4. **BLE gadget provisioning is not built.** The dongle lane has not published its GATT service or payload yet. The
   app supports manual address + pin, and TOFU, where the pin seen on first connect is saved. Asked for in NOTES.md.
5. **Shared-API gaps, worked around in the app:** no `secret` flag on `text()` (the password switch only masks the
   phone field); no `kbd.state` (the sheet shows `capabilities.textMethods`); planning is capped at 8 s in the core
   whatever `planDeadlineMs` says. All noted for shared-core.
6. Not built: early-commit speech (v4 6.4, gated on spike S5), ducking, pointer-mode auto-detection by foreground
   app (it's a manual switch, shown only when the gadget has a mouse), "Add a phone" QR (no hub any more), undo
   prompt on resend, teach mode, release signing and R8 rules.
7. Two-finger tap, real microphone speech and SSDP discovery could not be exercised on the emulator. They are
   covered by unit tests or code only.
