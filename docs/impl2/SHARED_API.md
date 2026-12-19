# Shared core public API (`mobile/shared`) — published by lane `shared-core`

Status: **v1.1 — implemented and tested** (81 JVM tests: unit, Python-parity and end-to-end against
the Samsung simulator + mock executor). Changes from v1 are listed at the bottom; all are additive
except the two marked **[semantics]**.

- Gradle: project `:shared` in `mobile/` (root `mobile/settings.gradle.kts`, wrapper `mobile/gradlew`).
  Android: `implementation(project(":shared"))`. iOS: framework **`Shared`** (static, `import Shared`),
  built by `./gradlew :shared:linkDebugFrameworkIosSimulatorArm64` / `...IosArm64`
  (or `:shared:assembleSharedXCFramework`).
- Kotlin package: **`app.remotetv.shared`** (everything below lives there unless noted).
- Kotlin 2.1, kotlinx.coroutines, kotlinx.serialization (`JsonObject` for tool args), Ktor 3.
- Behaviour and wire formats mirror the Python oracle in `hub/remotetv` (v4 plan 4.x, 6.x, 8.1, 8.3, 8.4).

## 1. Entry point: `RemoteBrain`

```kotlin
class RemoteBrain(
    config: BrainConfig,
    store: KeyValueStore,                  // platform secure storage (TV token, gadget pin)
    models: List<LocalModel> = emptyList(),// fallback chain, tried in order; empty = Tier 1 only
    driver: TvDriver? = null,              // optional: inject e.g. core.FakeTv() for previews / demo mode
    executor: ExecutorPort? = null,        // optional: inject e.g. core.FakeExecutor()
) {
    constructor(config: BrainConfig, store: KeyValueStore, models: List<LocalModel>)  // Swift-friendly
    // lifecycle
    suspend fun start()                    // connects TV (may show Allow on TV) + gadget in background;
                                           // with power mode + AI manager, also wakes the model once
    suspend fun stop()
    fun setForeground(foreground: Boolean) // remote on screen or not: drives the AI-on-demand keepalive (§8)

    // observable state (Android: collect flows; iOS: use the watch* callbacks below)
    val state: StateFlow<TvSnapshot>
    val outcomes: SharedFlow<Outcome>      // every finished command/request, newest last (outcome feed)
    val prompts: SharedFlow<BrainPrompt>   // confirmation questions (needs_confirmation)

    // pairing
    suspend fun pairTv(): PairResult       // asks the TV for permission (Allow prompt, ≤ 30 s)
    suspend fun pairGadget(host: String, port: Int, pinSha256: String?): PairResult  // TLS pin; null pin = TOFU
    fun configure(update: BrainConfig)     // e.g. TV host discovered, gadget address changed

    // Tier 0: remote buttons
    suspend fun key(key: String): Outcome  // logical key, see §3 ("volume_up", "ok", "power" ...)
    suspend fun keyDown(key: String, holdId: String): Outcome   // press-and-hold (4.8)
    fun keyHold(holdId: String)            // refresh every 100 ms while finger is down
    suspend fun keyUp(holdId: String): Outcome
    suspend fun pointer(dx: Int, dy: Int, click: Boolean = false): Outcome  // swipe pad (gadget mouse)

    // tools (8.3) from buttons: app grid, inputs, volume slider, keyboard
    suspend fun tool(name: String, args: JsonObject = JsonObject(emptyMap())): Outcome
    suspend fun toolJson(name: String, argsJson: String): Outcome  // Swift-friendly
    suspend fun text(text: String, submit: Boolean = false): Outcome  // keyboard to the TV
    suspend fun text(text: String, submit: Boolean, secret: Boolean): Outcome  // secret: typed, but "<secret>" in outcomes/logs
    val keyboard: StateFlow<KeyboardState?>   // hub kbd.state: method in force, reason, charset, maxLen
    suspend fun openKeyboard(): KeyboardState // text() uses this session until a submit or closeKeyboard()
    suspend fun setKeyboardMethod(method: String): KeyboardState  // "auto" | "network_text" | "hid_typing"
    suspend fun closeKeyboard(): KeyboardState?
    suspend fun apps(): List<AppInfo>

    // natural language: Tier 1 -> LocalModel chain -> validate -> risk -> dispatch
    suspend fun request(utterance: String): Outcome   // suspends while a prompt waits for answer()
    suspend fun answer(promptId: String, option: String): Outcome  // returns the asking request's final Outcome
    fun cancel()                           // cancels the running NL sequence (reason "user")

    // iOS-friendly observers (return a handle; call close() to stop)
    fun watchState(onChange: (TvSnapshot) -> Unit): Closeable
    fun watchOutcomes(onOutcome: (Outcome) -> Unit): Closeable
    fun watchPrompts(onPrompt: (BrainPrompt) -> Unit): Closeable
    fun watchCapabilities(onCaps: (BrainCaps) -> Unit): Closeable
    fun watchKeyboard(onChange: (KeyboardState) -> Unit): Closeable

    val capabilities: StateFlow<BrainCaps>
    val config: BrainConfig                // current config (after configure / pairGadget)
}
```

Kotlin `suspend` functions are exported to Swift as `async throws` (Swift 5.5+ / Kotlin 2.x);
call them from a `Task {}`. They never throw for TV/gadget errors: failures come back as an
`Outcome` with `status = FAILED`. They throw only on programmer errors (`IllegalArgumentException`).

Threading: all brain work runs on one serial dispatcher, so every method is safe from any thread.
Flows and `watch*` callbacks fire on that background dispatcher: hop to the main thread / `@MainActor`.

**Confirmation flow [semantics]:** `request("set volume to 90")` emits a `BrainPrompt` on `prompts`
(`options` e.g. `["Yes","No"]` or `["Confirm","Cancel"]`) and *stays suspended*. The UI shows it and
calls `answer(prompt.id, "Yes")`; the original `request()` then finishes, and `answer()` returns that
same final `Outcome`. No answer within 30 s → `CANCELLED` (`data.reason = "prompt_timeout"`). A model
question (`ask_user` with options) uses the same mechanism; the chosen option is fed back to the
planner. `Outcome.prompt` is only set when a nested question could not be asked (status
`NEEDS_CONFIRMATION`).

`Closeable` is `app.remotetv.shared.Closeable { fun close() }`.

## 2. Config and storage

Swift: Kotlin/Native exports no default arguments, so build configs with
`BrainConfig.companion.defaults().withTv(host:mac:).withGadget(host:port:pinSha256:).withInputs(inputs:)`
(also `withTvPorts`, `withTvName`, `withAudioOutput`, `withLanding`, `withPowerMode`). Public suspend funs are
`@Throws(Exception::class)`; suspend calls are allowed from any thread.

```kotlin
data class BrainConfig(
    val tvHost: String? = null,            // IP of the Samsung TV; null = not configured yet
    val tvMac: String? = null,             // for Wake-on-LAN (phone sends WoL)
    val tvName: String = "RemoteTV",       // name shown in the TV's Allow prompt (base64 in the URL)
    val tvRestPort: Int = 8001, val tvWsPort: Int = 8002, val tvUpnpPort: Int = 9197,
    val tvTls: Boolean = true,             // wss on 8002; false = ws on 8001 (simulator tests)
    val gadgetHost: String? = null, val gadgetPort: Int = 7878,
    val gadgetTls: Boolean = true,
    val gadgetPinSha256: String? = null,   // hex SHA-256 of the gadget's cert public key (SPKI)
    val audioOutput: String = "tv_speakers",   // "tv_speakers" -> absolute volume, else relative
    val inputs: List<InputPort> = emptyList(), // e.g. InputPort("HDMI1", "PlayStation")
    val planDeadlineMs: Long = 8000,
    val statePollMs: Long = 5000,
    val landing: String = "leave",         // after power-on: leave | home | app:<id> | last_app
    val keyIntervalMs: Long = 150,         // key pacing
    val wakeTimeoutMs: Long = 10_000,      // power-on evidence wait
    val uiReadyMs: Long = 5_000,           // wait after the TV answers, before landing
    // power mode and AI on demand (§8); withPowerMode(modelUrl, wakeUrl) for Swift
    val powerModelUrl: String? = null,     // e.g. "http://100.x.y.z:8000/v1"; null = on-device models only
    val powerModelId: String = "inkling-2-mini",
    val powerModelTimeoutMs: Long = 7_000, // per request, within planDeadlineMs
    val aiWakeUrl: String? = null,         // the machine's AI manager, e.g. "http://100.x.y.z:8090"
    val aiKeepaliveMs: Long = 300_000,     // wake this often while the remote is in use
    val aiWakeTimeoutMs: Long = 3_000,
    val aiActiveWindowMs: Long = 1_800_000,// "in use" = a command in the last 30 min
)

interface KeyValueStore {                  // implement with EncryptedSharedPreferences / Keychain
    fun get(key: String): String?
    fun put(key: String, value: String?)   // null deletes
}
class MemoryStore : KeyValueStore           // provided, for tests/previews
```

Keys used: `tv.token.<host>`, `tv.cert.<host>` (TV cert pin, learned), `tv.mac.<host>` (learned
Wi-Fi MAC for WoL), `gadget.pin.<host>` (gadget SPKI pin; stored on first use if none was given).

## 3. Commands

Logical keys for `key()` / `keyDown()` (same as HUB_API.md Tier 0): `power` (smart), `power_on`,
`power_off`, `volume_up`, `volume_down`, `mute`, `home`, `back`, `exit`, `ok`, `up`, `down`, `left`,
`right`, `menu`, `settings`, `source`, `info`, `guide`, `play`, `pause`, `play_pause`, `stop`,
`rewind`, `fast_forward`, `channel_up`, `channel_down`, `0`…`9`. Samsung names (`KEY_VOLUP`) are
also accepted.

Tools for `tool()` (8.3; args exactly as `hub/remotetv/ai/schema.py`):
`power{state:on|off}`, `set_volume{level}`, `adjust_volume{delta}`, `mute{on:true|false|"toggle"}`,
`switch_input{source}`, `launch_app{app, content:null}`, `list_apps{}`, `search_app{app, query}`,
`type_text{text, submit}`, `press_keys{keys, repeat, interval_ms}`, `media_control{action}`,
`set_channel{number, direction}`, `get_state{}`. (`navigate_menu`, `run_macro` exist in the
schema; no stored paths/macros on the phone yet → `unsupported`.)

`launch_app.content`: `null` is a plain launch. A string is deep-link launch data, sent as the
WebSocket launch's `metaTag` (`action_type` `DEEP_LINK`; REST can't carry it). One non-empty
line of at most 512 characters, else `FAILED`. Only a direct `tool()` call may set it; Tier 1's
and the model's is dropped. Same rules as the hub (HUB_API.md, tools); what each app accepts is
untested.

## 4. Results

```kotlin
enum class Status { VERIFIED, SENT_UNVERIFIED, FAILED, UNSUPPORTED, NEEDS_CONFIRMATION, CANCELLED }
    // .wire = "verified" | "sent_unverified" | ...

data class Outcome(
    val id: String,                 // request id (ULID-like)
    val source: String,             // "key" | "tool" | "text" | "nl"
    val input: String,              // key name / tool name / utterance
    val status: Status,
    val channel: String?,           // "samsung_ws" | "samsung_rest" | "upnp" | "wol" | "hid" | "ir" | "cec" | null
    val detail: String,             // human sentence ("Netflix is open", "I couldn't turn that into a safe action")
    val tier: String?,              // NL only: "tier1" | model name ("gemini-nano", "apple-fm") | null
    val steps: List<StepOutcome>,   // NL: one per tool call
    val prompt: BrainPrompt?,       // see "Confirmation flow"
    val data: JsonObject,           // e.g. {"apps":[...]} for list_apps, {"repeats":3} for keyUp,
                                    // {"reason":"preempted"} when cancelled, {"error":"E_BUSY"}
    val elapsedMs: Long,
    val understood: String?,        // NL: "Set volume to 20"
    val undoable: Boolean,          // NL: saying "undo" would revert it
)
data class StepOutcome(val n: Int, val tool: String, val args: JsonObject, val status: Status,
                       val channel: String?, val detail: String)
data class BrainPrompt(val id: String, val question: String, val options: List<String>)
```

## 5. State flow

```kotlin
data class TvSnapshot(
    val power: String?,             // "on" | "standby" | "off" | null (unknown — show "unknown", never guess)
    val powerEvidence: String?,     // "strong" | "weak" | null
    val volume: Int?, val muted: Boolean?,
    val app: String?,               // foreground app id, if known
    val input: String?,
    val volumeMode: String,         // "absolute" (slider) | "relative" (− / mute / + only)
    val tv: LinkState,              // TV WebSocket link
    val gadget: LinkState,          // executor link
    val running: String?,           // utterance of the running NL sequence, else null
    val ai: String,                 // power-mode AI (§8): ready | starting | off | failed | unreachable | none
)
enum class LinkState { ABSENT, CONNECTING, NEEDS_PAIRING, CONNECTED, UNREACHABLE, DENIED }
// tv: ABSENT = no tvHost; NEEDS_PAIRING = no token / waiting for Allow / token revoked;
// DENIED = the TV refused (user must allow it in the TV's device list); UNREACHABLE = off or not on Wi-Fi.
// gadget: CONNECTED once sys/hello caps arrive; UNREACHABLE also covers a pin mismatch.
data class PairResult(val ok: Boolean, val state: LinkState, val message: String, val pinSha256: String? = null)

data class BrainCaps(
    val keys: List<String>, val tools: List<String>,
    val textMethods: List<String>,  // "network_text" (TV IME) and/or "hid" (gadget keyboard)
    val pointer: Boolean,           // gadget mouse available -> show swipe pad
    val gadget: Map<String, Boolean>, // executor caps: kbd, mouse, consumer, cec, ir_tx, ...
    val models: List<String>,       // available LocalModel names, in chain order
)
data class AppInfo(val appId: String, val name: String)
data class InputPort(val port: String, val label: String? = null)
```

## 6. `LocalModel` (implemented per platform)

```kotlin
interface LocalModel {
    val name: String                       // "gemini-nano", "litert-gemma", "apple-fm", ...
    suspend fun isAvailable(): Boolean     // cheap; false -> skipped in the chain
    suspend fun complete(request: ModelRequest): ModelReply
}

data class ModelRequest(
    val system: String,                    // system prompt (same text as hub/remotetv/ai/prompt.py)
    val user: String,                      // user message incl. state, apps, inputs, recent context
    val tools: List<ToolSpec>,             // the 8.3 tools (name, description, JSON schema string)
    val toolsJson: String,                 // same, as a JSON array [{name, description, parameters}]
    val repairError: String?,              // non-null on the 2nd turn: why the last plan was rejected
    val timeoutMs: Long,
)
data class ToolSpec(val name: String, val description: String, val parametersJson: String)

data class ModelReply(
    val calls: List<ModelToolCall> = emptyList(),  // native tool calling (Apple FM)
    val text: String = "",                 // or: raw text; the core extracts JSON from it
)
data class ModelToolCall(val name: String, val argsJson: String)
```

Two ways to answer, both validated identically:

1. **Native tool calling** (Apple Foundation Models): return `calls`.
2. **JSON text** (Gemini Nano, LiteRT): return `text` containing either
   `{"calls":[{"name":"set_volume","args":{"level":20}}]}` or a bare array of the same objects.
   Code fences are stripped. Use `ModelRequest.toolsJson` and the helper
   `ToolSchema.jsonOutputInstructions()` (a prompt suffix describing that format) for constrained output.

Throw `ModelUnavailable` (or any exception) to fall through to the next model. Every reply goes
through validation (6.10) and the risk policy (6.11); an invalid reply gets one repair turn
(`repairError` set), then the next model is tried; if none succeeds the outcome is
`FAILED` "I couldn't turn that into a safe action". Tier 1 always runs first and needs no model.

## 8. Power mode and AI on demand

"Power mode" (addendum 01) is Inkling-2-Mini on a home GPU machine (the DGX Spark), an
OpenAI-compatible server over Tailscale or the LAN. With `powerModelUrl` set, the brain puts
`ai.OpenAiCompatModel` (name `"power"`) first in the model chain, before the on-device models.
It sends the same request as the hub's `dgx-spark` provider: native tools, thinking off.

With `aiWakeUrl` set too, the brain behaves like the hub with `[ai.wake]` (deploy/spark/README.md):

- `start()` wakes the AI manager once ("the remote opened").
- `setForeground(true)` wakes it now. After that it wakes every `aiKeepaliveMs` (5 min), but only
  while the remote is in use, meaning a command (`key`, `keyDown`, `pointer`, `tool`, `text`,
  `request`, `answer`) in the last `aiActiveWindowMs` (30 min). This is the owner's "only while
  used" policy, the same as the hub's. A remote left on screen and unused only checks `/status`,
  so the machine can unload the model after its own idle time (30 min) and `TvSnapshot.ai` shows
  `"off"`. The first command after a quiet spell wakes it right away. While the model loads, the
  brain checks `/status` every 5 s, so `ai` turns `"ready"` soon. `setForeground(false)` sends
  nothing. Android: call it from the activity's `onStart`/`onStop`. iOS: call it from
  `scenePhase` changes.
- If a request needed the AI and no model answered, the brain asks the manager to start it, and
  the outcome's `detail` says what is happening, with the hub's exact text (`ai.AiWake.MESSAGES`):
  "The AI is waking up (a couple of minutes). Simple commands like "open netflix" work now.", "The AI
  just became ready. Please try again.", "The AI couldn't start. …", or "The AI computer is off or
  offline. …". Tier 1 phrases never depend on it.

The connection is plain HTTP to the machine's Tailscale address. Android already permits cleartext
(`network_security_config`). iOS may need an ATS exception for it.

## 7. Lower-level pieces (public, for tests and advanced use)

- `core.Tier1.match(text, Tier1Context): Tier1Match?` (alias `parse`) — fast-path grammar, 100 % parity
  with the Python Tier 1; `core.Tier1.resolveName(name, table)`.
- `ai.Validator.validatePlan(calls, ctx)`, `ai.Risk.assess(calls, text, state, ctx)`, `ai.ToolSchema`
  (`toolSpecs()`, `toolsJson()`, `jsonOutputInstructions()`), `ai.Prompt.SYSTEM_PROMPT`,
  `ai.LocalPlanner(models, deadlineMs, ...)`; `core.PlanValidator.validate(...)` (brain-side checks).
- `core.TvDriver` (interface) / `tv.SamsungTv(TvConfig, store)` — Ktor driver: `connect()`, `pair()`,
  `sendKey()`, `launchApp()`, `listApps()`, `sendText()`, `getVolume()`, `setVolume()`, `setMute()`,
  `getMute()`, `movePointer()`, `getState()`, `wakeOnLan()`, `forgetPairing()`.
- `core.ExecutorPort` (interface) / `exec.ExecutorClient(transportFactory)` with
  `exec.TcpTransport(host, port, tls, pinSha256)`; `call(op, args, ttlMs)` returns
  `core.ExecReply(ok, r, err, msg, delivery)` and never throws; framing per 8.4 (4-byte BE length +
  JSON, `exec.Framing`). `exec.ExecTransport` is the pluggable transport (BLE later).
- `core.FakeTv`, `core.FakeExecutor` — in-memory stand-ins for previews, UI tests and a demo mode.

## Changes

v1.2 → v1.3 (2026-12-18, android-instant-ready lane), additive + readiness semantics:
- Added: `RemoteBrain.startSaved()`, `RemoteBrain.resumeSaved()`, `RemoteBrain.wakeTv()`, `RemoteBrain.timingLog`; `TvDriver.connectSaved()`, `checkLiveness()`, `noteFreshBootEvidence()`, `hasObservedStandby`; `ConnState.NEEDS_PAIRING`; `Wol.normalizeMac()` / `Wol.isValidMac()`. Existing `BrainConfig` and `RemoteBrain.start()` signatures/defaults for Swift and legacy integrations are unchanged.
- **[semantics]** `ConnState.DEGRADED` maps to `LinkState.UNREACHABLE` (never `CONNECTED`), `LinkState.CONNECTED` publishes from driver events before catalog/state polls, `pairTv()` returns promptly once authenticated, `configure()` updates `ChannelRouter.cfg` and invalidates in-flight catalog/state on host change, and OkHttp WebSocket ping keepalive is wired on Android/JVM.

v1.1 → v1.2 (2026-12-05, AI-on-demand lane), additive only:
- Added: `BrainConfig.powerModelUrl/powerModelId/powerModelTimeoutMs/aiWakeUrl/aiKeepaliveMs/aiWakeTimeoutMs/aiActiveWindowMs`
  and `withPowerMode()`; `RemoteBrain.setForeground()`; `TvSnapshot.ai`; `ai.OpenAiCompatModel`,
  `ai.AiWaker`, `ai.AiWake`; `LocalPlanner(waker)`. See §8.

v1 → v1.1 (2026-12-05, shared-core lane):
- **[semantics]** `answer()` returns the final `Outcome` of the request that asked; `request()` stays
  suspended while its prompt is open (see "Confirmation flow").
- **[semantics]** `Outcome.prompt` is only used for un-askable nested questions.
- Added: `RemoteBrain(driver, executor)` injection + 3-arg constructor; `config`; `watchCapabilities`;
  `BrainConfig.gadgetTls/landing/keyIntervalMs/wakeTimeoutMs/uiReadyMs`; `Outcome.understood/undoable`;
  `PairResult` definition; `core.FakeTv/FakeExecutor`; store keys `tv.cert.*`, `tv.mac.*`.
- Tier 1 refuses to type secrets (`type my password …` → `UNSUPPORTED`), a deliberate deviation from
  the Python brain.
- Known iOS limits: gadget TLS with a pin fails closed on iOS (ktor-network-tls exposes no peer cert;
  only trust-on-first-use without pin works) and the TV cert pin is not learned on iOS. Needs a
  Network.framework transport. Info.plist needs `NSLocalNetworkUsageDescription` and
  `NSAllowsLocalNetworking`.
