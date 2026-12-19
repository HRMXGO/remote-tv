HRMXGO/remote-tv · /private/tmp/remote_tv_ready_20261218 · android-instant-ready · main ec18091ff38f43153100f875c7450f112730fc51 · America/Los_Angeles (PST)

# Phase 3 Report · First Frame and Runtime · 2026-12-18 23:35 PST

- **Plan:** `docs/plans/instant_ready/instant_ready_20261218_230120_v2.md` (v2)
- **Approved scope:** Phases 1, 2, 3 in sequence (explicit user approval via handoff `instant_ready_handoff_20261218_230700.md`).
- **Status:** Phase 3 implementation, full mobile JVM test suites, lint, and debug APK build complete. Coverage (JaCoCo diff gate), emulator/simulator runtime benchmarks, and git close-out are owned by the coordinator.

## Implementation Summary
- **Ready-gated UI rendering & state matrix (`ButtonLogic.kt`, `RemoteScreen.kt`, `MainActivity.kt`):**
  - Added pure `RemoteSurface` (`SETUP`, `POWER_READY`, `NEEDS_ACTION`, `FULL_REMOTE`), `ButtonLogic.remoteSurface()`, `ButtonLogic.powerAction()`, `ButtonLogic.canDispatchRemoteCommand()`, and `ButtonLogic.canDispatchTileClick()`.
  - Gated full remote controls (Talk, NL box, D-pad/Swipe pad, Volume, Inputs, Apps, Keyboard sheet) strictly on `LinkState.CONNECTED` for a non-blank saved host; keyboard sheet dismisses automatically if the link drops.
  - While connecting or offline/degraded (`POWER_READY`), renders a lightweight Material 3 surface with an immediate, accessible **Turn on TV** button (coalesced explicit ON, no dialog, no scan, no wait screen, no artificial delay, no automatic power or pairing), honest status wording (never claims unknown network state is verified off), direct **Pairing** and **Settings** access, and wake outcome feed.
  - Automatically swaps to `FULL_REMOTE` on accepted `LinkState.CONNECTED` and fires the redacted `first_ready_frame` debug timing hook (`RtvTiming`).
  - **Layout stability fix (post-emulator check):** Moved full-remote `Feed(vm, feed)` below `DPad`/`SwipePad` in `RemoteScreen.kt` (keeping offline `Feed` in place) so incoming mute/wake outcomes never shift Power, Volume, or D-pad controls under a repeat tap.
  - **Cold-boot latency correction (post-emulator timing QA):**
    - Removed `refreshNanoStatus()` from `RemoteViewModel.init` (`SettingsScreen` already runs it at entry).
    - Deduplicated `liteRt.warmUpIfReady()` in `BrainHolder` via a once-only delayed post-auth schedule (`scheduleLiteRtWarmupOnce`: waits for `LinkState.CONNECTED` up to 1.5 s then delays 250 ms) so LiteRT no longer starts twice from activity and VM or contends with cold authentication.
    - Eliminated redundant synchronous Keystore IPC on the saved-session connect path (`RemoteChannel.kt`, `RemoteBrain.kt`): captured one short-lived local `sentToken` under the final lock for both credential gating and `openWs(sentToken)` (zero new token cache), skipped redundant `tokens.token` and `tokens.certSha256` rewrites when unchanged, reused the single `checkPin()` read in `learnCert()`, and removed redundant `d.paired` reads around `SamsungTv.connectSaved()`. Proven by counting-store regression assertion in `SavedSessionAuthTest` (1 token read, 1 cert read, 0 unchanged writes).
  - Kept genuine pairing/refusal action screens (`NEEDS_ACTION`), first-time setup (`SETUP`), top-bar Pairing/Settings navigation, and confirmation dialogs (`prompt` AlertDialog) accessible in every state.
- **Command & Quick Settings tile gating (`RemoteViewModel.kt`, `TileServices.kt`):**
  - Gated remote control command dispatch (`key`, `holdKey`, `pointer`, `tool`, `launchApp`, `switchInput`, `setVolume`, `mute`, `power(false)`, `refreshApps`, keyboard, and NL `request`) on active `LinkState.CONNECTED`; kept `wakeTv()`, `power(true)`, pairing, prompts, and settings always usable.
  - Cleared `_apps` immediately when `settings.tvHost` changes so stale apps from TV A never appear for TV B.
  - Updated `RemoteTileService` to start saved-only connections (`startSavedInBackground("tile")`), track the rendered host, show distinct subtitles (`Connecting…`, `Pair in app`, `Refused on TV`, `TV offline`), and guard `onClick()` with `ButtonLogic.canDispatchTileClick()` both before and after `ensureStarted()` to drop stale disconnected or post-host-change clicks.
- **Coordinator-approved Phase 1 review refinements integrated and verified:**
  - Online silent saved attempts pause after **1** attempt when already online (preventing repeated Allow prompts on a revoked token), while observed offline/standby → `"on"` boot transitions retain bounded `savedSilentLimit` retries.
  - Pre-entry cancellation cleanup, counting cancelled opened silent sockets against retry limits, redacting URLs/tokens from connect errors, protecting in-progress explicit pairing from concurrent missing-credential auto-connects, not refreshing `lastRx` on REST liveness probes, and triggering reconnect on failed probes (`RemoteChannel.kt`, `RemoteChannelReviewFixesTest.kt`).
  - Preserved helper refinements: `KeystoreStore.kt` keeps no plaintext cache in memory (preserving transient-failure retention + cached `SecretKey`), and `TvHttp.kt` wires 30 s OkHttp WebSocket ping on Android/JVM while leaving `commonMain` and `iosMain` signatures untouched.
- **Documentation (`mobile/androidApp/README.md`, `docs/impl2/SHARED_API.md`):**
  - Documented saved-only startup, ready-gated UI, fast disconnected Turn on TV, tile gating, redacted `RtvTiming` logcat instrumentation, and additive `v1.3` shared API changes.

## Files Changed (Phase 3 delta)
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/ui/ButtonLogic.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/ui/MainActivity.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/ui/RemoteScreen.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/ui/RemoteViewModel.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/tile/TileServices.kt`
- `mobile/androidApp/src/test/kotlin/app/remotetv/android/ButtonLogicTest.kt`
- `mobile/androidApp/src/test/kotlin/app/remotetv/android/AppBrainSimTest.kt`
- `mobile/shared/src/jvmTest/kotlin/app/remotetv/shared/tv/SavedSessionAuthTest.kt` (aligned online silence assertion to 1 attempt + fresh boot recovery)
- `mobile/androidApp/README.md`
- `docs/impl2/SHARED_API.md`

## Migration, Configuration & Deployment
- None. No manifest permissions, database/schema migrations, TLS/pin downgrades, or new runtime dependencies.

## Tests Run
- `cd /private/tmp/remote_tv_ready_20261218/mobile && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug`
  - `:shared:jvmTest`: **155 tests, 0 failures, 0 errors, 0 skipped** (includes `SavedSessionAuthTest`, `RemoteChannelReviewFixesTest`, `TvRelinkTest`, `SamsungTvSimTest`, `BrainCoreTest`, `BrainE2eTest`, `WolTest`, `CatalogTest`, `BrainAiWakeTest`, and all Python parity suites).
  - `:androidApp:testDebugUnitTest`: **74 tests, 0 failures, 0 errors, 0 skipped** (includes full `ButtonLogicTest` state matrix, `AppBrainSimTest.savedStoreColdStartWarmReuseDropAndFirstKeyWithoutExplicitPairingFallback` with 0 `allow_prompt` events verified in simulator logs, `AppSettingsTest`, `KeystoreStorePolicyTest`, and existing Android suites).
  - `:androidApp:lintDebug`: **PASSED (0 errors)**.
  - `:androidApp:assembleDebug`: **PASSED** — clean debug APK at `mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk` (117 MB).
- After moving full-remote `Feed(vm, feed)` below `DPad`/`SwipePad`: `cd /private/tmp/remote_tv_ready_20261218/mobile && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew :androidApp:lintDebug :androidApp:assembleDebug` — **PASSED** (0 errors, updated debug APK rebuilt).
- After cold-boot latency correction: `cd /private/tmp/remote_tv_ready_20261218/mobile && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew :shared:jvmTest --tests '*SavedSessionAuthTest*' --tests '*RemoteChannelReviewFixesTest*' --tests '*TvRelinkTest*' --tests '*SamsungTvSimTest*' :androidApp:testDebugUnitTest --tests '*AppBrainSimTest*' :androidApp:lintDebug :androidApp:assembleDebug` — **PASSED** (0 failures, 0 lint errors, updated debug APK rebuilt).

## Coordinator verification
See [final verification](verification.md) for the combined JaCoCo measurements, device scope, benchmark procedure and remaining limitations. The provisional results below describe the phase at handoff.

## Coverage Gate
- Coordinator owns disposable JaCoCo diff coverage measurement (≥85% changed executable lines) concurrently before close-out; unmeasured is not green until coordinator completes coverage evidence.

## Performance & Latency
- **Coordinator baseline (Android emulator/local sim prior to changes):** median authenticated **1360 ms** after Android START, first frame **866 ms**, **3/7** cold taps missed at launch +400 ms.
- **Implemented latency reductions:** saved-only connection starts in `MainActivity.onCreate()` before Compose; zero synchronous `KeystoreStore` reads in `RemoteBrain` constructor; `LinkState.CONNECTED` published on driver events before catalog/state polls; healthy session reuse avoids reconnects; disconnected WoL fires before REST/UPnP/catalog/WS waits and skips the fixed 5 s `uiReadyMs` sleep for default `"leave"` landing.
- **Instrumentation ready for coordinator:** redacted debug tag `RtvTiming` logs monotonic `config_loaded`, `start_requested`, `connect_started`, `authenticated`, `reused_session`, `first_ready_frame`, `wake_tap`, `wake_first_packet`, `wake_verified`, and `wake_ready` without tokens, hosts, MACs, or text. Coordinator will collect paired after-measurements on the disposable emulator and local simulator.

## Code Size
The final patch adds 1,553 production lines and removes 324, including the shared session coordinator, Android UI, lifecycle and wake paths. Existing tracked files together account for +2,037 and −328 lines before the new reports. Three new tests add another 927 lines. This exceeds the early estimate, primarily due to connection lifecycle and cancellation handling, reconfiguration safety and their tests.

## Invariants Verified
- **Full controls render and dispatch only on active authenticated `LinkState.CONNECTED`:** Proven by `ButtonLogicTest.remoteSurfaceGatesFullControlsOnAuthenticatedConnection` and `commandAndTileDispatchGateOnAuthenticatedLinkAndCurrentHost`.
- **Disconnected/unknown Power always issues safe explicit ON without dialog or stale OFF:** Proven by `ButtonLogicTest.powerActionIssuesSafeOnWhenDisconnectedOrUnknownAndOffOnlyWhenConnectedOn`.
- **Stale Quick Settings tile clicks blocked on offline or host change:** Proven by `ButtonLogicTest.commandAndTileDispatchGateOnAuthenticatedLinkAndCurrentHost`.
- **Saved-store cold start + warm reuse + drop + recovery + first key with zero explicit pairing fallback and zero simulator Allow prompts:** Proven by `AppBrainSimTest.savedStoreColdStartWarmReuseDropAndFirstKeyWithoutExplicitPairingFallback`.
- **Redacted timing hooks emit no host, token, or text:** Proven by `AppBrainSimTest.savedStoreColdStartWarmReuseDropAndFirstKeyWithoutExplicitPairingFallback` and `RemoteChannelReviewFixesTest.connectErrorsNeverLeakTokenUrlInExceptionOrStateDetail`.

## Remaining Risks & Follow-up
- **Real physical TV & Wi-Fi validation pending:** All tests ran against the local Python Samsung simulator and loopback TCP/UDP servers; real-device cold-start timing, physical Samsung TV WoL/network-standby behavior, and Android Keystore hardware-backed latency require explicit live validation separately.
- **Coordinator gates pending before close-out:** Disposable JaCoCo diff coverage (≥85% changed executable lines), paired emulator/simulator monotonic benchmarks (`RtvTiming`), trial-merge full suites (including Python/web/iOS suites per repository profile), and git commit/push/PR/merge remain with the coordinator.
- **Non-Android targets:** iOS `TvHttp.kt` and `RemoteBrain.start()` were intentionally kept default-preserving; iOS can opt into `startSaved()`/`wakeTv()` separately if desired.
