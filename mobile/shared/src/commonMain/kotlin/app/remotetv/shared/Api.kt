package app.remotetv.shared

import kotlinx.serialization.json.JsonObject

/** Public API types (docs/impl2/SHARED_API.md §2, §4, §5). */

data class BrainConfig(
    val tvHost: String? = null,
    val tvMac: String? = null,
    val tvName: String = "RemoteTV",
    val tvRestPort: Int = 8001,
    val tvWsPort: Int = 8002,
    val tvUpnpPort: Int = 9197,
    val tvTls: Boolean = true,
    val gadgetHost: String? = null,
    val gadgetPort: Int = 7878,
    val gadgetTls: Boolean = true,
    val gadgetPinSha256: String? = null,
    val audioOutput: String = "tv_speakers",
    val inputs: List<InputPort> = emptyList(),
    val planDeadlineMs: Long = 8000,
    val statePollMs: Long = 5000,
    /** Power-on landing: "leave" | "home" | "app:<id>" | "last_app". */
    val landing: String = "leave",
    /** Key pacing between taps (ms). */
    val keyIntervalMs: Long = 150,
    /** Wake evidence timeout (ms) — how long power-on waits for the TV to answer. */
    val wakeTimeoutMs: Long = 10_000,
    /** UI-ready wait after power-on (ms). */
    val uiReadyMs: Long = 5_000,
    /** "Power mode": Inkling-2-Mini on a home GPU machine, an OpenAI-compatible server over
     *  Tailscale or the LAN, e.g. "http://100.x.y.z:8000/v1". Tried before the on-device models.
     *  null = on-device models only. */
    val powerModelUrl: String? = null,
    val powerModelId: String = "inkling-2-mini",
    /** Per-request limit for the power model (ms), within [planDeadlineMs]. */
    val powerModelTimeoutMs: Long = 7_000,
    /** That machine's AI manager (deploy/spark), e.g. "http://100.x.y.z:8090": it loads the model
     *  when the remote opens and unloads it when idle. null = the model is assumed always on. */
    val aiWakeUrl: String? = null,
    /** While the app is in the foreground, wake the AI manager this often (ms). */
    val aiKeepaliveMs: Long = 300_000,
    val aiWakeTimeoutMs: Long = 3_000,
    val aiActiveWindowMs: Long = 1_800_000, // keepalives stop this long after the last command
) {
    // Swift-friendly builders (Kotlin/Native exports no default arguments).
    fun withTv(host: String?, mac: String?): BrainConfig = copy(tvHost = host, tvMac = mac)
    fun withTvPorts(restPort: Int, wsPort: Int, upnpPort: Int, tls: Boolean): BrainConfig =
        copy(tvRestPort = restPort, tvWsPort = wsPort, tvUpnpPort = upnpPort, tvTls = tls)
    fun withTvName(name: String): BrainConfig = copy(tvName = name)
    fun withGadget(host: String?, port: Int, pinSha256: String?): BrainConfig =
        copy(gadgetHost = host, gadgetPort = port, gadgetPinSha256 = pinSha256)
    fun withInputs(inputs: List<InputPort>): BrainConfig = copy(inputs = inputs)
    fun withAudioOutput(output: String): BrainConfig = copy(audioOutput = output)
    fun withLanding(landing: String): BrainConfig = copy(landing = landing)
    /** Power mode on (both URLs) or off (nulls); see [powerModelUrl] and [aiWakeUrl]. */
    fun withPowerMode(modelUrl: String?, wakeUrl: String?): BrainConfig =
        copy(powerModelUrl = modelUrl, aiWakeUrl = wakeUrl)

    companion object {
        fun defaults(): BrainConfig = BrainConfig()
    }
}

data class StepOutcome(
    val n: Int,
    val tool: String,
    val args: JsonObject,
    val status: Status,
    val channel: String?,
    val detail: String,
)

data class BrainPrompt(val id: String, val question: String, val options: List<String>)

/**
 * The keyboard the phone is typing into (the hub's `kbd.state`, v4 6.9): the method in force and
 * what it can take. [charset] is "any" for the TV's own keyboard, or every character the gadget's
 * USB keyboard (US layout) can type.
 */
data class KeyboardState(
    val open: Boolean,
    val session: String,
    val method: String,       // "network_text" | "hid_typing"
    val reason: String,       // why this method ("chosen on the phone", "no gadget keyboard; ...")
    val trigger: String,      // "user" | "flow"
    val charset: String,
    val maxLen: Int,
)

data class Outcome(
    val id: String,
    val source: String,             // "key" | "tool" | "text" | "nl"
    val input: String,
    val status: Status,
    val channel: String?,
    val detail: String,
    val tier: String? = null,       // NL: "tier1" | model name | null
    val steps: List<StepOutcome> = emptyList(),
    val prompt: BrainPrompt? = null,
    val data: JsonObject = JsonObject(emptyMap()),
    val elapsedMs: Long = 0,
    /** NL: what the brain understood ("Set volume to 20"). */
    val understood: String? = null,
    /** NL: true when an "undo" request is available for this outcome. */
    val undoable: Boolean = false,
)

enum class LinkState { ABSENT, CONNECTING, NEEDS_PAIRING, CONNECTED, UNREACHABLE, DENIED }

data class TvSnapshot(
    val power: String? = null,
    val powerEvidence: String? = null,
    val volume: Int? = null,
    val muted: Boolean? = null,
    val app: String? = null,
    val input: String? = null,
    val volumeMode: String = "absolute",
    val tv: LinkState = LinkState.ABSENT,
    val gadget: LinkState = LinkState.ABSENT,
    val running: String? = null,
    /** Power-mode AI on the home GPU machine (AI on demand): "ready", "starting" (loading, a couple
     *  of minutes), "off" (asleep; also until the AI manager first answers), "failed" (couldn't start),
     *  "unreachable" (machine off or offline), or "none" (no AI manager configured). Simple
     *  commands (Tier 1) never depend on it. Same values as the hub's state `ai`. */
    val ai: String = "none",
)

data class BrainCaps(
    val keys: List<String> = emptyList(),
    val tools: List<String> = emptyList(),
    val textMethods: List<String> = listOf("network_text"),
    val pointer: Boolean = false,
    val gadget: Map<String, Boolean> = emptyMap(),
    val models: List<String> = emptyList(),
)

data class PairResult(val ok: Boolean, val state: LinkState, val message: String, val pinSha256: String? = null)
