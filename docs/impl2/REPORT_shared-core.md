# REPORT — lane `shared-core` (KMP phone brain)

Date: 2026-12-05. Scope: `mobile/shared/`, `mobile/settings.gradle.kts`, `mobile/build.gradle.kts`,
`mobile/gradle*`, `mobile/gradle.properties` (+ `mobile/.gitignore`, `mobile/local.properties` (gitignored)).
Public API: `docs/impl2/SHARED_API.md` (v1 was published early; it is now v1.1 and matches the code). Nothing is committed.

## What works

The Python brain is ported to a Kotlin Multiplatform module, package `app.remotetv.shared`, with
targets JVM, Android (`androidTarget`, minSdk 26) and iOS (arm64, simulatorArm64, x64; static
framework `Shared` plus an XCFramework task).

| Area | Kotlin | Python oracle | State |
|---|---|---|---|
| Entry point | `RemoteBrain` (`state`/`outcomes`/`prompts` flows, `watch*` callbacks for Swift, pairing, keys, hold, pointer, tools, text, NL, prompts) | `core/hub.py` + `core/coordinator.py` | done, tested |
| Router, channels, idempotency | `core/Router.kt` (`ChannelRouter`, `Catalog`, `ExecContext`) | `core/router.py` | done, tested |
| Power and landing (6.6) | `core/Power.kt` (WoL from the phone, CEC/IR from the gadget, held CEC wake with confirmation) | `core/power.py` | done, tested (CEC wake on the sim end to end) |
| Text (6.9) | `core/Text.kt` (network_text, or HID typing with a prefix diff and 64-key batches) | `core/text.py` | done, tested |
| Plan validation (6.1, 6.7, 6.11) | `core/PlanValidator.kt` | `core/validator.py` | done, tested |
| State (4.4) | `core/State.kt` | `core/state.py` | done |
| Coordinator (4.7, 4.8) | `core/Coordinator.kt`: Tier 0 with pre-emption; holds with credits, stall and caps; NL admission (one runs, one waits); again/undo context; prompts; dispatch rules (6.12) | `core/coordinator.py` | done, tested. The hub's session, WebSocket envelope and replay cache are dropped: one phone is one brain (addendum §4) |
| Tier 1 (6.3) | `core/Tier1.kt` (+ a `Difflib` port) | `core/tier1.py` | **100% parity: 4812/4812** |
| Schema, prompt, entities, validation, risk | `ai/Schema.kt`, `Prompt.kt`, `Entities.kt`, `Validate.kt`, `Risk.kt` | `ai/*.py` | **parity: 703/703** validate+risk cases; tool-schema JSON byte-identical |
| Planner | `ai/Planner.kt` `LocalPlanner` over `LocalModel` (chain order, `isAvailable`, native tool calls or JSON text with fences, one repair turn, confirm/cancel, context) | `ai/planner.py` | done; offline eval **76/76, same as Python** |
| `LocalModel` interface | `LocalModel.kt` (as in SHARED_API §6) | `ai/providers/base.py` | done |
| Samsung driver | `tv/SamsungTv.kt` + `RemoteChannel`, `RestUpnp`, `Wol`, `TvHttp` (expect/actual: OkHttp on JVM and Android, Darwin on iOS) | `tv/driver.py`, `remote.py`, `http.py` | done, 19 sim tests |
| Executor client (8.4) | `exec/Framing.kt`, `ExecutorClient.kt`, `Transport.kt` (`ExecTransport`, `TcpTransport` TCP+TLS with an SPKI SHA-256 pin or trust-on-first-use), `ExecutorOps.kt`, `ExecKeymap.kt` | `execclient/*.py` | done, 17 tests against the mock executor |
| Fakes | `core/Fakes.kt` `FakeTv`, `FakeExecutor` (for previews and a demo mode via `RemoteBrain(..., driver = FakeTv())`) | `core/fakes.py` | done |

Deliberate differences from Python (all documented in SHARED_API.md "Changes"):
- Tier 1 refuses to type secrets: `type my password …` returns `UNSUPPORTED`. Python types it verbatim.
- `answer(promptId, option)` returns the final outcome of the request that asked; `request()` stays
  suspended while its prompt is open.
- Executor caps: there is no hub socket. The gadget is reached by `BrainConfig.gadgetHost/Port`
  (default 7878, TLS on) or by `pairGadget(host, port, pin)`. The pin is stored as `gadget.pin.<host>`.

## Build and run

```bash
brew install openjdk@17                       # JDK (gradle formula pulls JDK 27, which is too new for KGP)
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
cd mobile
./gradlew :shared:jvmTest                     # all tests (needs hub/.venv for the oracle)
./gradlew :shared:compileDebugKotlinAndroid   # Android target (needs sdk.dir in mobile/local.properties)
./gradlew :shared:compileKotlinIosSimulatorArm64 :shared:compileKotlinIosArm64   # iOS Kotlin compile (no Xcode needed)
./gradlew :shared:linkDebugFrameworkIosSimulatorArm64   # iOS framework: NEEDS Xcode (fails here, expected)
./gradlew :shared:assembleSharedXCFramework             # XCFramework for mobile/iosApp: NEEDS Xcode
```

Without an Android SDK, `:shared` configures JVM and iOS only (`-Premotetv.android=false`, or when no
`sdk.dir`/`ANDROID_HOME` is found). Gradle wrapper 8.14.3; Kotlin 2.2.0; AGP 8.11.1; Ktor 3.2.3;
coroutines 1.10.2; serialization 1.9.0. The root `build.gradle.kts` declares the Kotlin, Compose
compiler and AGP plugins with `apply false`, so `androidApp` applies them without versions.

Tests pick their own ports: the simulator uses free port bases in 28000–28900, and the executor
bridges use OS-assigned loopback ports. Tests never touch a real TV, network device or cloud.

## Tests and results

Final run: `./gradlew :shared:jvmTest --rerun` → **81 tests, 0 failures** (also clean on two
earlier full runs).

| Suite | Tests | What it covers |
|---|---|---|
| `ai.Tier1ParityTest` | 3 | Python `tier1.match` vs Kotlin, run live through `ai_parity_oracle.py` with `hub/.venv`. 2406 utterances (eval set, the hub's Tier 1 cases and 2100+ generated variants) × 2 catalog/input setups: **4812/4812 identical**. Normalisation 2406/2406 |
| `ai.ValidateParityTest` | 1 | `ai/validate.py` + `risk.py` vs Kotlin: **703/703** (274 valid plans with the same normalised calls and risk verdict, 429 rejections with the same message) |
| `ai.EvalParityTest` | 2 | Offline eval set (`general.jsonl`) with a scripted model: **76/76**, same outcome, calls and grade as Python |
| `ai.PlannerTest` | 13 | Native calls, JSON text (fenced or bare), repair, fall-through, deadline, confirm/cancel, PIN refusal, context expiry, schema byte-identity |
| `core.BrainCoreTest` | 22 | `RemoteBrain` on `FakeTv`/`FakeExecutor`/scripted models: taps; holds (credits, stall at most 2, no repeats after up); HID fallback only on provable non-delivery; set_volume verified vs soundbar unsupported; launch and unknown app; mute and inputs; power on via WoL; power-on failing honestly; power off by key (strong evidence) or CEC; network and HID text; Tier 1 + undo/again; loudness guard confirmed and declined; Tier 2 tool calls and JSON fallthrough; no model fails closed; PIN refusal; secret typing refused; pre-emption; outcome feed and state flow |
| `core.BrainE2eTest` | 4 | **End to end, no hub:** `RemoteBrain` built from `BrainConfig` → Python Samsung **simulator** (pairing Allow, keys, UPnP volume readback, app list and launch, mute, loudness confirmation, text); denied pairing → `DENIED`; **gadget**: mock executor (`--mock-sim`, same simulated TV) over **TCP+TLS with a pinned key**: TV in standby → "turn on the tv" → CEC wake → verified on; HID typing; power off over CEC; gadget TOFU pairing stores the pin, wrong pin → unreachable |
| `exec.FramingTest` | 7 | 8.4 framing: round trip, oversize, partial and split reads, garbage, delivery classes, keymap |
| `exec.ExecutorClientTest` | 10 | Against `remotetv_exec --mock` through plain and TLS bridges: hello/caps, hid.key (also Samsung names), hid.seq/hid_type, IR, CEC wake and power status, unsupported → not delivered, E_EXPIRED, TLS pin ok/TOFU/mismatch, unreachable, reconnect with re-subscribe and `usb.state` events |
| `tv.SamsungTvSimTest` | 19 | Pairing (auto, manual, deny, revoked token), no surprise Allow prompt, paced keys, apps, UPnP volume/mute, text and IME, pointer, standby and WoL, MAC learning, reconnect, plain ws, unreachable fails fast |

**Tier 1 coverage on the eval set** (the number addendum §4 asks to grow): of 76 cases, Tier 1
answers 29 and 20 of those match the expected calls. 7 more of the 29 are cases where the eval
expects a confirmation, question or refusal, which the plan validator then adds (loudness), and
2 are context follow-ups. By category, Tier 1 answers single_tool 11/15 (10 correct), entity 5/10
(4 correct), follow_up 0, out_of_scope 0. The grammar was **not** widened yet; parity came first.

Also compiled: `compileDebugKotlinAndroid`, `compileKotlinIosSimulatorArm64`, `compileKotlinIosArm64`
all succeed. iOS **linking** fails with `MissingXcodeException`, as expected without Xcode.

## Toolchain installs (exact)

```bash
brew install openjdk@21 gradle   # gradle 9.9.3 installed (+ openjdk 27 as its dependency). The openjdk@21
                                 # step failed (Homebrew KeyError while a concurrent brew ran); not needed.
# openjdk@17 (17.0.21.1) was already present at /opt/homebrew/opt/openjdk@17 (installed by a parallel lane);
# used via JAVA_HOME. Gradle wrapper generated with:
JAVA_HOME=/opt/homebrew/opt/openjdk@17 gradle wrapper --gradle-version 8.14.3 --distribution-type bin
```

The Android SDK at `/opt/homebrew/share/android-commandlinetools` (platform android-36, build-tools
37.0.0) was installed by the android lane; `mobile/local.properties` points to it. No Xcode. No pip
installs: the tests use the existing `hub/.venv` and the `openssl` CLI.

## Deferrals and risks

- **iOS pinning (main risk).** On iOS, gadget TLS **with a pin fails closed**: ktor-network-tls
  gives no access to the peer certificate, so only trust-on-first-use without a pin works. The TV's
  certificate pin is also not learned on iOS. Needs a Network.framework `RawSocket` actual. No iOS
  binary has been linked or run; Kotlin/Native runtime regex behaviour (`\p{L}`) is unverified.
- **5.10 security profile is partial.** The transport is TLS with a pinned server key. There is no
  mutual authentication (per-executor client key) and no 200 ms heartbeat sender yet. The dongle
  lane must agree on what the gadget expects; if it needs a client key or certificate,
  `TcpTransport` must add it.
- **BLE transport** is not built (`ExecTransport` is ready for it). BLE provisioning itself is the
  dongle/ios/android lanes' work (UUIDs proposed in NOTES.md).
- **Tier 1 grammar not widened** (addendum §4). Next step: add synonyms, TV app names and two-step
  requests behind the parity test, and measure on the eval set.
- **Android target** is compile-checked only. The Android socket and HTTP code duplicates the JVM
  code (no shared jvm+android source set) and has not run on a device.
- **Not ported:** the hub's session/WebSocket API and replay cache (not needed on a phone);
  `navigate_menu`/`run_macro` return `unsupported` (no stored paths yet); partial-utterance
  streaming (`nl.partial`), since the shells send final text; multi-phone coordination (each phone is
  its own brain; the gadget serialises with `seq`/TTL); the Python token-file format.
- **Threading.** The brain runs on one serial dispatcher; flows and callbacks fire off the main
  thread, so the UIs must hop to the main thread (documented).
- **Parallel lanes.** Other lanes' simulators on fixed ports (e.g. base 29500) collided with naive
  free-port checks on macOS. The test helpers now probe 127.0.0.1 explicitly or use OS-assigned
  ports (`testutil/Ports.kt`).
