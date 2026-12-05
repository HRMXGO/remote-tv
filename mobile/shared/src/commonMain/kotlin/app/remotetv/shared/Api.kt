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
