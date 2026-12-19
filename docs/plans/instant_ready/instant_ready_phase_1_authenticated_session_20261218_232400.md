HRMXGO/remote-tv · /private/tmp/remote_tv_ready_20261218 · android-instant-ready · main ec18091ff38f43153100f875c7450f112730fc51 · America/Los_Angeles (PST)

# Phase 1 Report · Authenticated Session · 2026-12-18 23:24 PST

- **Plan:** `docs/plans/instant_ready/instant_ready_20261218_230120_v2.md` (v2)
- **Approved scope:** Phases 1, 2, 3 in sequence (explicit user approval via handoff `instant_ready_handoff_20261218_230700.md`).
- **Status:** Phase 1 implementation and targeted tests complete; JaCoCo diff coverage and emulator/simulator benchmarks owned by coordinator concurrently.

## Implementation Summary
- **Under-lock saved-session & explicit pairing split (`RemoteChannel.kt`, `SamsungTv.kt`, `TvConfig.kt`, `TvDriver.kt`):**
  - Enforced credential, refusal/auth/cert-mismatch block, and silent-attempt limit checks inside `RemoteChannel.lock` on every implicit connect (`allowPairing = false`), including reconnect, `ensureWs()`, `prewarm()`, `connectSaved()`, keys, tiles, and relink.
  - Shared single-flight in-flight connects (`InFlightConnect`) across concurrent callers with waiter-counted cancellation so one caller timing out does not abort another, sole-waiter cancellation cleans up the socket and resets transitional `CONNECTING`/`AWAITING_ALLOW` states, and `close()` aborts active handshakes cleanly into `ConnState.CLOSED`.
  - Separated `savedConnectTimeoutMs` (default 3 s) from the 30 s first-pair `allowTimeoutMs`, preserved stored credentials on silence, kept silent saved connects out of `AWAITING_ALLOW`/`NEEDS_PAIRING`, bounded automatic silent attempts (`savedSilentLimit`), and enabled reset on credible fresh boot evidence (`noteFreshBootEvidenceNow()` on offline/standby → `"on"` REST transitions) while keeping real refusals (`DENIED`, `UNAUTHORIZED`, enforced `CERT_MISMATCH`) blocked until explicit user action (`pair()` / `acceptNewCert()`).
  - Preserved legacy `SamsungTv` boot reconnect semantics (`silentExhaustionDenied = true` default) and `RemoteChannel` acceptance rule (`checkPin()`, require `ms.channel.connect`, `learnCert()`).
- **Wired WebSocket keepalive & bounded liveness (`TvHttp.kt` Android and JVM, `RemoteChannel.kt`):**
  - Enabled 30-second WebSocket pings for Android and JVM via OkHttp. Kept the original shared signature and iOS transport.
  - Added bounded `checkLiveness()` for foreground reuse: immediately reuses healthy sessions within `livenessFreshMs`, probes idle sessions with a bounded timeout, drops half-open sockets to `DEGRADED`, and drops write-failed sockets to `DEGRADED`.
- **Event-driven readiness & off-critical-path catalog (`RemoteBrain.kt`, `Router.kt`, `State.kt`, `Ports.kt`):**
  - Mapped `ConnState.DEGRADED` to `LinkState.UNREACHABLE` (never `CONNECTED`).
  - Attached generation-guarded driver `conn_state` listeners so `LinkState.CONNECTED` publishes on the brain serial dispatcher immediately upon `ms.channel.connect` before catalog refresh, state polls, volume reads, AI wake, or gadget connect.
  - Made `pairTv()` return promptly after authentication while scheduling catalog + state refresh in background; prevented failed connects from triggering `catalog.refresh()`.
  - Added additive `startSaved()` and `resumeSaved()` on `RemoteBrain` (retaining `start()` and all Swift `BrainConfig`/`RemoteBrain` signatures unchanged).
  - Removed synchronous `store.get(...)` calls from `RemoteBrain` construction (deferred cached catalog load off the connect critical path and lazy gadget pin lookup inside the transport factory).
  - Queued `configure()` through an unlimited `Channel` drained before every command/tile/pair/start dispatch, updated mutable `router.cfg`, cleared stale TV state (`StateStore.clearTvState()`), and invalidated in-flight `Catalog` refreshes on host change.
- **Android entry, Keystore resilience, and redacted timing hooks (`MainActivity.kt`, `BrainHolder.kt`, `KeystoreStore.kt`):**
  - Started saved-only connection in `MainActivity.onCreate()` before `setContent`, with foreground recovery in `onStart()` and preserved AI foreground policy in `onStart()`/`onStop()`.
  - Preserved encrypted preferences in `KeystoreStore` on transient exceptions (`ProviderException`, `KeyStoreException`, `UnrecoverableKeyException`, `IOException`, etc.), removing only on provably permanent decrypt failures (`isPermanentDecryptFailure`), and retained only a Keystore key handle. The review removed the proposed cache of decrypted settings.
  - Added debug-only redacted `RtvTiming` timing hooks (`config_loaded`, `start_requested`, `connect_started`, `authenticated`, `reused_session`, `first_ready_frame`) with zero tokens, hosts, MACs, or text logged.
- **Test isolation (`BrainE2eTest.kt`):** Isolated `simOffThenOn` to loopback via `TvConfig.forSim` sharing `MemoryStore` so zero household broadcasts occur.

## Files Changed
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/tv/TvDriver.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/tv/TvConfig.kt`
- `mobile/shared/src/androidMain/kotlin/app/remotetv/shared/tv/TvHttp.kt`
- `mobile/shared/src/jvmMain/kotlin/app/remotetv/shared/tv/TvHttp.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/tv/RemoteChannel.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/tv/SamsungTv.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/core/Ports.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/core/Router.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/core/State.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/RemoteBrain.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/brain/KeystoreStore.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/brain/BrainHolder.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/ui/MainActivity.kt`
- `mobile/shared/src/jvmTest/kotlin/app/remotetv/shared/core/BrainE2eTest.kt`
- `mobile/shared/src/jvmTest/kotlin/app/remotetv/shared/core/TvRelinkTest.kt`
- `mobile/shared/src/jvmTest/kotlin/app/remotetv/shared/tv/SavedSessionAuthTest.kt` (new)
- `mobile/androidApp/src/test/kotlin/app/remotetv/android/KeystoreStorePolicyTest.kt` (new)

## Migration, Configuration & Deployment
- None. No manifest permissions, schema, TLS/pin downgrades, or runtime dependencies added.

## Tests Run
1. `cd /private/tmp/remote_tv_ready_20261218/mobile && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew :shared:jvmTest --tests '*TvRelinkTest*' --tests '*BrainE2eTest*'` — **PASSED** (isolated loopback WoL baseline check).
2. `cd /private/tmp/remote_tv_ready_20261218/mobile && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew :shared:jvmTest --tests '*SavedSessionAuthTest*' --tests '*TvRelinkTest*' --tests '*SamsungTvSimTest*' --tests '*CatalogTest*' --tests '*BrainAiWakeTest*' :androidApp:testDebugUnitTest --tests '*KeystoreStorePolicyTest*'` — `SavedSessionAuthTest`, `SamsungTvSimTest`, `CatalogTest`, `BrainAiWakeTest` passed; exposed Kotlin `by fake` delegation issue in `TvRelinkTest`.
3. After fixing non-`SamsungTv` `connectSaved` dispatch: `cd /private/tmp/remote_tv_ready_20261218/mobile && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew :shared:jvmTest --tests '*SavedSessionAuthTest*' --tests '*TvRelinkTest*' :androidApp:testDebugUnitTest --tests '*KeystoreStorePolicyTest*'` — **PASSED** (0 failures).

## Coordinator verification
See [final verification](verification.md) for the combined JaCoCo measurements, device scope, benchmark procedure and remaining limitations. The provisional results below describe the phase at handoff.

## Coverage Gate
- Delegated to coordinator per handoff (`Coordinator will collect coverage/benchmarks concurrently and complete report evidence`). Target remains ≥85% changed executable lines via disposable JaCoCo agent before close-out.

## Performance & Latency
- Eliminated synchronous `KeystoreStore.get(...)` calls from `RemoteBrain` construction (verified 0 store reads in `TvRelinkTest`) and removed catalog blocking from `pairTv()` and saved-session readiness publication.
- In local simulator `SavedSessionAuthTest.validSavedTokenConnectsFastWithoutPromptAndReusesHealthySession`: saved-token authentication and healthy-session reuse both completed well below budgets (`<1500 ms` test bound; coordinator collecting formal monotonic paired benchmarks over local simulator and emulator).

## Code Size
- Tracked diff at Phase 1 completion (excluding untracked new test files): 17 files changed, +1036 / -200 lines (includes `TvRelinkTest` +102 and `BrainE2eTest` +9/-2; new test files `SavedSessionAuthTest.kt` +481, `KeystoreStorePolicyTest.kt` +32).

## Invariants Verified
- **No implicit TLS attempt without credentials:** Enforced under `RemoteChannel.lock` (`SavedSessionAuthTest.noTokenStartSavedNeverOpensSocketOrPrompts`, `revokedTokenClearsCredentialsAndStopsAllAutomaticRetries`).
- **Ready only on accepted `ms.channel.connect`:** Proven by `SavedSessionAuthTest.delayedHandshakeOnlyReadyAfterChannelConnectAndConcurrentCallersShareFlight` and `droppedAndHalfOpenSessionsMoveOfflineImmediately`.
- **DEGRADED is offline, never ready:** Proven by `SavedSessionAuthTest.droppedAndHalfOpenSessionsMoveOfflineImmediately` and `TvRelinkTest.failedSavedConnectNeverTriggersCatalogSocketAndDegradedIsOffline`.
- **Silent sessions preserve token, stay out of pairing UI, bound attempts, and recover on credible fresh boot:** Proven by `SavedSessionAuthTest.silentSavedSessionPreservesTokenStaysOutOfPairingUiBoundsAttemptsAndRecoversOnFreshBoot`.
- **Refusal / unauthorized / enforced cert mismatch halt auto-retries:** Proven by `SavedSessionAuthTest.revokedTokenClearsCredentialsAndStopsAllAutomaticRetries`, `lateRefusalAndCancellationAndCloseDuringHandshakeLeaveCleanState`, `enforcedCertMismatchStopsAutomaticRetriesUntilAccepted`.
- **Host reconfiguration invalidates stale catalog/state/dispatch:** Proven by `TvRelinkTest.configureHostChangeInvalidatesStaleCatalogAndPreventsOldHostDispatch`.
- **Transient Keystore errors preserve encrypted values:** Proven by `KeystoreStorePolicyTest`.

## Risks & Follow-up
- Phase 2 implements fast disconnected WoL-first wake, tap coalescing, MAC host-change hygiene, and post-wake boot relinking.
- Phase 3 gates Android UI/tiles strictly on authenticated `LinkState.CONNECTED`, adds lightweight offline power action, full state-matrix tests, and app doc updates.
