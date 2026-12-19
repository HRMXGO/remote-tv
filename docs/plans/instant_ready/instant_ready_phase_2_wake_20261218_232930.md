HRMXGO/remote-tv · /private/tmp/remote_tv_ready_20261218 · android-instant-ready · main ec18091ff38f43153100f875c7450f112730fc51 · America/Los_Angeles (PST)

# Phase 2 Report · Wake · 2026-12-18 23:29 PST

- **Plan:** `docs/plans/instant_ready/instant_ready_20261218_230120_v2.md` (v2)
- **Approved scope:** Phases 1, 2, 3 in sequence (explicit user approval via handoff `instant_ready_handoff_20261218_230700.md`).
- **Status:** Phase 2 implementation and targeted tests complete; JaCoCo diff coverage and formal simulator/emulator benchmarks owned by coordinator concurrently.

## Implementation Summary
- **MAC validation & host-change hygiene (`Wol.kt`, `SamsungTv.kt`, `AppSettings.kt`, `RemoteViewModel.kt`):**
  - Added `Wol.normalizeMac()` / `Wol.isValidMac()` rejecting malformed, all-zero, and broadcast MACs, plus `onFirstPacket` timing hook on `Wol.send()` and guaranteed failure when zero datagrams leave.
  - Updated `SamsungTv.wakeOnLan()` to target only the selected TV's valid configured or host-scoped learned MACs, returning honest `UNSUPPORTED` (absent MAC) or `FAILED` (invalid MAC or zero datagrams sent) with `delivered = false`.
  - Added `AppSettings.resolvedTvMac()` and updated `RemoteViewModel.chooseTv()` / `setTvHost()` so switching to a different TV host with no discovered MAC clears `tvMac` instead of copying the previous TV's MAC.
- **Fast disconnected wake, coalescing & safety (`Power.kt`, `RemoteBrain.kt`, `Ports.kt`, `Fakes.kt`, `RemoteViewModel.kt`):**
  - Added distinct disconnected ON wake (`RemoteBrain.wakeTv()` + `PowerSequencer` fast disconnected path) and coalesced concurrent/duplicate wake taps (`runCoalescedWake` in `RemoteBrain`, `_waking` guard in `RemoteViewModel`).
  - Fires the saved-target WoL burst immediately before any REST, UPnP, catalog, WS, or model wait; never follows a fast WoL burst with a racing `KEY_POWER` toggle.
  - Fixed `PowerSequencer` so `UNSUPPORTED` or `delivered=false` WoL is never counted as sent, and gadget `wol.tx` filters only valid MACs from the updated `router.cfg.tvMacs`.
  - Replaced `wasReachable: Boolean` with explicit `PreWakeBaseline` (`REACHABLE_ON`, `OBSERVED_OFFLINE`, `UNKNOWN`) so fast disconnected wake never invents a strong offline→on transition from an unknown baseline and verifies only with genuine strong power evidence or authenticated WS session readiness.
  - Preserved fresh-checked network-standby `KEY_POWER` ordering (`hasObservedStandby` + `powerKeyIfStandby()`) for the established standby path, connected OFF confirmation, gadget/CEC held confirmation, and custom landing semantics.
  - Separated `power_verified` from `control_ready` in `StepResult.data`, removed the fixed `uiReadyMs` (5 s) sleep when effective landing is `"leave"` (preserving it for CEC-forced Home and custom landings), and added bounded background boot relinking (`startWakeRelink`) so slow TVs booting past `wakeTimeoutMs` automatically authenticate once awake.
  - Wired redacted debug timing hooks (`wake_tap`, `wake_first_packet`, `wake_verified`, `wake_ready`).

## Files Changed (Phase 2 delta)
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/tv/Wol.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/tv/SamsungTv.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/core/Ports.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/core/Fakes.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/core/Power.kt`
- `mobile/shared/src/commonMain/kotlin/app/remotetv/shared/RemoteBrain.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/brain/AppSettings.kt`
- `mobile/androidApp/src/main/kotlin/app/remotetv/android/ui/RemoteViewModel.kt`
- `mobile/shared/src/jvmTest/kotlin/app/remotetv/shared/core/BrainCoreTest.kt`
- `mobile/shared/src/jvmTest/kotlin/app/remotetv/shared/core/BrainE2eTest.kt`
- `mobile/shared/src/jvmTest/kotlin/app/remotetv/shared/tv/WolTest.kt`
- `mobile/androidApp/src/test/kotlin/app/remotetv/android/AppSettingsTest.kt`

## Migration, Configuration & Deployment
- None. No manifest, schema, or dependency changes.

## Tests Run
1. `cd /private/tmp/remote_tv_ready_20261218/mobile && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew :shared:jvmTest --tests '*BrainCoreTest*' --tests '*BrainE2eTest*' --tests '*WolTest*' :androidApp:testDebugUnitTest --tests '*AppSettingsTest*'` — **PASSED** (all 41 shared tests + Android `AppSettingsTest`, 0 failures).

## Coordinator verification
See [final verification](verification.md) for the combined JaCoCo measurements, device scope, benchmark procedure and remaining limitations. The provisional results below describe the phase at handoff.

## Coverage Gate
- Delegated to coordinator per handoff (`Coordinator will collect coverage/benchmarks concurrently and complete report evidence`). Target remains ≥85% changed executable lines via disposable JaCoCo agent.

## Performance & Latency
- Removed pre-WoL REST timeout (~1.5 s) from disconnected wake and removed fixed 5 s `uiReadyMs` wait for default `"leave"` landing.
- Loopback UDP test (`BrainE2eTest.disconnectedWakeSendsFirstLoopbackUdpPacketBeforeSlowRestAndRejectsMalformedMac`) confirmed first 102-byte magic packet arrives well under 300 ms even with REST blackholed (against a 2000 ms REST timeout); `BrainCoreTest.wakeTvCoalescesDuplicateTapsAndSkipsUiReadyWaitForDefaultLeave` confirmed default `"leave"` skips a 4000 ms `uiReadyMs` wait. Coordinator collecting formal monotonic paired benchmarks.

## Code Size
- Cumulative tracked diff through Phase 2 (excluding untracked Phase 1 new test files): 25 files changed, +1564 / -246 lines (Phase 2 delta ≈ +528 / -46 lines across production + tests).

## Invariants Verified
- **No stale MAC on host change:** Proven by `AppSettingsTest.resolvedTvMacNeverCarriesStaleMacOntoNewHost` and `BrainCoreTest.hostChangeClearsRouterMacsSoExecutorNeverSendsStaleWol`.
- **Absent / malformed MAC and zero datagrams reported honestly:** Proven by `BrainCoreTest.wakeTvReportsMissingOrFailedWolHonestlyAndNeverToggles`, `BrainE2eTest.disconnectedWakeSendsFirstLoopbackUdpPacketBeforeSlowRestAndRejectsMalformedMac`, and `WolTest.normalizesAndValidatesMacs`.
- **Duplicate wake taps coalesced:** Proven by `BrainCoreTest.wakeTvCoalescesDuplicateTapsAndSkipsUiReadyWaitForDefaultLeave`.
- **Fast WoL burst never followed by racing toggle; established standby preserved:** Proven by `BrainCoreTest.wakeTvReportsMissingOrFailedWolHonestlyAndNeverToggles`, `BrainCoreTest.powerOnFromNetworkStandbyWithThePowerKey`, and `BrainE2eTest.powerOnFromNetworkStandbyEndToEnd`.
- **No invented strong evidence from unknown baseline:** Proven by `BrainCoreTest.disconnectedWakeNeverInventsStrongEvidenceFromWeakUnknownBaseline`.
- **Slow boot beyond `wakeTimeoutMs` relinks automatically without prompting:** Proven by `BrainE2eTest.slowBootBeyondWakeTimeoutStillRelinksAutomaticallyWithSavedToken`.

## Risks & Follow-up
- Phase 3 wires ready-gated Android UI rendering, lightweight disconnected Turn on TV screen, command & quick-tile gating, full state-matrix + saved-store simulator tests, and app documentation updates.
