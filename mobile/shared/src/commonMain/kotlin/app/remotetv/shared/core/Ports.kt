package app.remotetv.shared.core

import app.remotetv.shared.AppInfo
import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import kotlinx.serialization.json.JsonObject

/**
 * What the core (router, power, text) needs from the TV driver. Mirrors Python's
 * interfaces.TVDriver + the optional methods the router probes with getattr.
 * Convention (CONTRACT_CHANGES.md): a FAILED result means provably not delivered unless
 * data["ambiguous"] == true.
 */
interface TvDriver {
    /** Python values: idle | connecting | awaiting_allow | connected | degraded | denied | unauthorized | unreachable | cert_mismatch | closed */
    val connectionState: String
    /** true once a token is stored for this TV. */
    val paired: Boolean
    suspend fun connect()
    /** Reconnect with a stored token; never shows the Allow prompt. Default: connect(). */
    suspend fun prewarm() = connect()
    /** Connect using only saved credentials (never shows an Allow prompt). */
    suspend fun connectSaved(): Boolean {
        if (!paired) return false
        prewarm()
        return connectionState == "connected"
    }
    /** Verify an existing connected session is healthy; drops half-open sockets. */
    suspend fun checkLiveness(timeoutMs: Long = 1500L): Boolean = connectionState == "connected"
    /** Reset automatic silent-retry budget after credible fresh boot evidence (never clears refusal). */
    fun noteFreshBootEvidence() {}
    suspend fun close()
    suspend fun sendKey(key: String, press: String = "Click"): StepResult
    /** [metaTag]: launch data for the app (a deep link); null = a plain launch. */
    suspend fun launchApp(appId: String, metaTag: String? = null): StepResult
    suspend fun listApps(): List<AppInfo>
    suspend fun sendText(text: String, submit: Boolean = false): StepResult
    suspend fun getVolume(): Int?
    suspend fun setVolume(level: Int): StepResult
    /** null = not supported (router falls back to the mute toggle key). */
    suspend fun setMute(on: Boolean): StepResult? = null
    suspend fun getMute(): Boolean? = null
    /** Network pointer (Samsung remote mouse); null = not supported. */
    suspend fun movePointer(dx: Int, dy: Int): StepResult? = null
    suspend fun getState(): TVState
    /** True when the driver recently observed the TV explicitly reporting network standby. */
    val hasObservedStandby: Boolean get() = false
    suspend fun wakeOnLan(): StepResult
    /** Network standby: the power key, sent only when the TV itself reports PowerState "standby"
     *  (it toggles). SENT_UNVERIFIED when sent; UNSUPPORTED when the TV isn't in network standby. */
    suspend fun powerKeyIfStandby(): StepResult =
        StepResult(ToolCall("power_key_if_standby", JsonObject(emptyMap())), Status.UNSUPPORTED, null, "not supported")
}

/** Executor reply as the router sees it (8.4 + client-side E_CONN / E_TIMEOUT). */
data class ExecReply(
    val ok: Boolean,
    val r: JsonObject = JsonObject(emptyMap()),
    val err: String? = null,
    val msg: String? = null,
    /** "done" | "not_delivered" | "ambiguous" | null */
    val delivery: String? = null,
)

/** What the core needs from the executor client (the gadget). call() never throws. */
interface ExecutorPort {
    suspend fun call(op: String, args: JsonObject, ttlMs: Int = 1500): ExecReply
    /** {"kbd","mouse","consumer","cec","ir_tx","ir_rx","wol",...} -> bool; all false (or empty) if unreachable. */
    suspend fun capabilities(): Map<String, Boolean>
    suspend fun close() {}
}
