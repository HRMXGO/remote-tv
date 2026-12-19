HRMXGO/remote-tv · /private/tmp/remote_tv_ready_20261218 · android-instant-ready · main ec18091ff38f43153100f875c7450f112730fc51 · America/Los_Angeles (PST)

# Android launch and wake verification · 18 December 2026, Pacific time

[Approved plan](instant_ready_20261218_230120_v2.md) · [Session](instant_ready_phase_1_authenticated_session_20261218_232400.md) · [Wake](instant_ready_phase_2_wake_20261218_232930.md) · [Controls](instant_ready_phase_3_first_frame_and_runtime_20261218_233500.md)

## Scope and builds
The regular debug APK uses Samsung Wi-Fi control and standard Wake-on-LAN destinations. Its SHA-256 is `35ce96b3b729dcb004086e8c209b5523f805ea36f029c35a5d8f0a1c51868c0f`. Android SDK 37.0.0 apksigner verified its v2 signature. No personal devices, household TV, live hub, or Spark were involved. An isolated API 36 arm64 Pixel 6 emulator used the repository’s Samsung simulator on the Mac loopback interface. Physical performance and network standby remain unverified.

## Correctness and coverage
From mobile with JDK 17 and SDK 36, `./gradlew :shared:jvmTest :androidApp:testDebugUnitTest` passed 155 shared and 74 Android tests, with zero failures and skips. `./gradlew :androidApp:lintDebug :androidApp:assembleDebug` succeeded with 15 warnings and no lint errors. From hub, `.venv/bin/python -m pytest -q` passed 304 (one warning). From the repository, `node --test web/tests/*.mjs` passed 14 (16 skipped), and `mobile/iosApp/Tools/run_tests.sh` passed 81 and typechecking. The Swift verification uses a stub.

JaCoCo 0.8.14, changed executable Kotlin lines against ec18091, 85% gate. From mobile, the temporary verification commands were `.gradle/ready-qa/run.sh` and `(cd .gradle/ready-device-qa && ./build.sh lane --keep-internet)`, followed by emulator navigation, debug-only probe collection and `(cd .gradle/ready-device-qa && ./report.sh)`. Only the disposable coverage APK contains the test receiver. Verified 321 runtime class IDs and checked probe arrays against JaCoCo’s merge of five process dumps from the same build. An unchanged common expect declaration has no executable code. Count its platform implementations independently. The two unit suites covered 781/1,151 lines. Emulator coverage added 217 unique lines for **998/1,151 (86.71%), pass**. The tile service itself has no direct hits (0/10). Its eligibility tests live in ButtonLogic (16/16). Partial coverage includes KeystoreStore (14/21), view model (36/55), remote screen (109/115), RemoteBrain (313/347), and RemoteChannel (282/332).

The first coverage snapshot omitted the fake Spark manager script. Restoring the test fixture fixed the timeout. A second correction preserved Kotlin module metadata when instrumenting classes. Neither required a production dependency. The final measured code includes the single saved-token read and the control movement fix.

## Runtime observations
- No automatic first pairing. A saved cold launch accepted Up without a fresh prompt. Revoking access produced a refusal. Foregrounding again did not prompt. Manual Pair recovered access. A Samsung TV may still display its own prompt when it rejects a previously valid token.
- Repeated taps at identical Mute coordinates muted and unmuted without sending Power. The first version shifted controls when the command feed grew. The final version puts that feed after the D-pad.
- Fast wake benchmark with a silent REST listener and a fresh injected loopback driver per sample, `:shared:jvmTest --tests qa.FirstWolBench.firstPacket`. After one warm-up, five samples of the same power-on command had median first valid UDP receipt of **1,507.792 ms before and 0.876 ms after** (about 1,721×). The dedicated wakeTv entry measured 0.748 ms median and 29.712 ms on its first invocation. These are JVM dispatch measurements, separate from UI and boot.
- The TV simulator listens on base+9, so the normal APK’s UDP 7/9 did not wake it. macOS disallowed a loopback relay on those ports. A separate scratch build changed only the WoL destination and port to the emulator host alias and 29509. One Turn on TV tap from disconnected standby sent the first packet after 8 ms in the app. The test host observed a valid packet within 41.24 ms including adb and polling. Three valid packets arrived, and the simulator woke and authenticated after 3.135 s. Up then worked with zero pairing prompts or toggle keys. The ordinary APK contains no simulator override.

## Matched normal debug runs
Measured with an idle emulator, one TV simulator and no competing Gradle build. Each build was installed over the same pairing using adb install -r. One unmeasured launch preceded seven cold and seven warm starts per build. The baseline ran first. Cold launches force-stopped the app. Warm launches recreated the activity in the same process. Measured Android activity start, authenticated link publication in logcat and the Compose ready marker separately.

| Median in ms | ec18091 | Final |
|---|---:|---:|
| Android cold launch (TotalTime) | 968 | 752 |
| Android START to CONNECTED | 1,504 | 1,408 |
| Android warm launch | 124 | 117 |
| Config read interval | uninstrumented | 1 |
| Saved connection attempt to authentication | uninstrumented | 985 |
| Android START to ready marker, cold | uninstrumented | 1,520 |
| Android START to ready marker, warm | uninstrumented | 116 |
| Android START to healthy reuse notification | uninstrumented | 8 |

The final build reached authenticated state 1.07× faster and Android cold display 1.29× faster. The warm display was 1.06× faster. The cold 300 ms authentication and 500 ms usable-remote targets were missed on this debug emulator. The user's original >12 s report came from different hardware and is not a directly comparable measurement. The simulator did not reproduce the original TV's slow acceptance. The marker is an app-side indication of composition, not a physical screen timestamp.

The seven fixed-coordinate probes issued 400 ms after am start -W returned reached the TV 1/7 times cold and 7/7 times warm on each build. On the candidate, six probes preceded the full remote. In a separate five-launch series, all five Up commands issued 60–62 ms after the final build's ready marker reached the simulator once. There were no extra approval prompts. The first candidate showed slower warm activity creation under concurrent load. The final revision removed duplicate model work and repeated token reads and was retested with matched conditions.

Timing helpers from the disposable baseline worktree were `hub/.venv/bin/python -B .dev/measure.py final234621_old 7`, `hub/.venv/bin/python -B .dev/measure_candidate.py final234621_new 7` and `hub/.venv/bin/python -B .dev/measure_frame.py final234621_frame 5`. All support files were temporary verification tools. The project test suites remain self-contained.

## Additional precompilation diagnostic
Four further cold/warm pairs per APK after `adb -s emulator-5584 shell cmd package compile -m speed -f app.remotetv.android` on the disposable emulator only. Android cold display fell from 612.5 to 429.5 ms and cold CONNECTED from 1,294 to 977 ms. Warm display fell from 111.5 to 106 ms. The new build's median cold ready marker still took 1,128.5 ms. These results isolate some code-loading overhead and do not replace the primary debug comparison. Precompilation is not required by the app.

## Limitations
Cold readiness remains above the desired budget. Normal paired reconnection, explicit repair and immediate wake have simulator evidence. The app cannot make a TV accept revoked credentials, provide a MAC if none is known, or restore power when the TV disables its network interface. Production wake still requires Power On with Mobile and a reachable local network. No install on a personal device or deployment is included.
