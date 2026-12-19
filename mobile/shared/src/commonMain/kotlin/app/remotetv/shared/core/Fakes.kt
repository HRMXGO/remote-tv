package app.remotetv.shared.core

import app.remotetv.shared.AppInfo
import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import app.remotetv.shared.jsonOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** In-memory TV (port of hub/remotetv/core/fakes.py FakeTV). For tests, previews and a demo mode:
 *  `RemoteBrain(config, store, models, driver = FakeTv())`. */
class FakeTv(
    var power: String = "on",
    var volume: Int = 12,
    var muted: Boolean = false,
    var wakeDelayMs: Long = 50,
    apps: List<AppInfo>? = null,
    var upnp: Boolean = true,
    connected: Boolean = true,
) : TvDriver {
    var app: String? = null
    val apps = (apps ?: Catalog.DEFAULT_APPS).toMutableList()
    var connected = connected
    val keys = mutableListOf<String>()
    val texts = mutableListOf<Pair<String, Boolean>>()
    val launches = mutableListOf<String>()
    var wolCount = 0
    var failKeys = false
    var keyDelayMs = 0L
    override var connectionState: String = if (connected) "connected" else "unreachable"
    override val paired: Boolean = true

    override suspend fun connect() {
        if (power == "on") { connected = true; connectionState = "connected" }
    }

    override suspend fun close() { connected = false }

    private fun ok(ch: String, call: ToolCall, status: Status = Status.SENT_UNVERIFIED, detail: String = "") =
        StepResult(call, status, ch, detail)

    override suspend fun sendKey(key: String, press: String): StepResult {
        val call = ToolCall("key", jsonOf("key" to key))
        if (failKeys || power != "on" || !connected) return StepResult(call, Status.FAILED, "samsung_ws", "socket not connected")
        if (keyDelayMs > 0) delay(keyDelayMs)
        keys += key
        when (key) {
            "KEY_VOLUP" -> volume = minOf(100, volume + 1)
            "KEY_VOLDOWN" -> volume = maxOf(0, volume - 1)
            "KEY_MUTE" -> muted = !muted
            "KEY_POWER" -> { power = "standby"; connected = false; connectionState = "unreachable" }
            "KEY_HOME" -> app = null
        }
        return ok("samsung_ws", call)
    }

    /** The metaTag of each launchApp, in order (null = a plain launch). */
    val metaTags = mutableListOf<String?>()

    override suspend fun launchApp(appId: String, metaTag: String?): StepResult {
        val call = ToolCall("launch_app", jsonOf("app" to appId))
        metaTags += metaTag
        if (power != "on") return StepResult(call, Status.FAILED, "samsung_rest", "TV not reachable")
        if (apps.none { it.appId == appId }) return StepResult(call, Status.FAILED, "samsung_rest", "404 unknown app")
        app = appId
        launches += appId
        return ok("samsung_rest", call, Status.VERIFIED, "running")
    }

    override suspend fun listApps(): List<AppInfo> = apps.toList()

    override suspend fun sendText(text: String, submit: Boolean): StepResult {
        val call = ToolCall("type_text", jsonOf("text" to text, "submit" to submit))
        if (power != "on" || !connected) return StepResult(call, Status.FAILED, "samsung_ws", "socket not connected")
        texts += text to submit
        return ok("samsung_ws", call)
    }

    override suspend fun getVolume(): Int? = if (power != "on" || !upnp) null else volume

    override suspend fun setVolume(level: Int): StepResult {
        val call = ToolCall("set_volume", jsonOf("level" to level))
        if (!upnp) return StepResult(call, Status.UNSUPPORTED, "upnp", "no UPnP")
        if (power != "on") return StepResult(call, Status.FAILED, "upnp", "TV not reachable")
        volume = level.coerceIn(0, 100)
        return ok("upnp", call)
    }

    override suspend fun getState(): TVState =
        if (power != "on") TVState(power = null)
        else TVState(power = "on", volume = if (upnp) volume else null, muted = if (upnp) muted else null, app = app,
            evidence = mapOf("power" to "strong"))

    /** WoL does nothing ('Power On with Mobile' off). */
    var wolIgnored = false
    /** Simulate absent TV MAC (UNSUPPORTED). */
    var wolUnsupported = false
    /** Simulate UDP send failure (FAILED). */
    var wolFailed = false
    /** Network standby: the TV reports "standby" over REST and the power key wakes it. */
    var netStandby = false
    var powerKeys = 0
    override val hasObservedStandby: Boolean get() = netStandby

    override suspend fun wakeOnLan(): StepResult {
        if (wolUnsupported) return StepResult(ToolCall("wake_on_lan"), Status.UNSUPPORTED, "wol", "no TV MAC known", jsonOf("delivered" to false))
        if (wolFailed) return StepResult(ToolCall("wake_on_lan"), Status.FAILED, "wol", "no datagrams sent", jsonOf("delivered" to false))
        wolCount++
        if (power != "on" && !wolIgnored) CoroutineScope(Dispatchers.Default).launch { delay(wakeDelayMs); power = "on" }
        return StepResult(ToolCall("power", jsonOf("state" to "on")), Status.SENT_UNVERIFIED, "wol", data = jsonOf("delivered" to true))
    }

    override suspend fun powerKeyIfStandby(): StepResult {
        val call = ToolCall("power_key_if_standby", jsonOf())
        if (power == "on" || !netStandby) return StepResult(call, Status.UNSUPPORTED, null, "not in network standby")
        powerKeys++
        keys += "KEY_POWER"
        CoroutineScope(Dispatchers.Default).launch { delay(wakeDelayMs); power = "on" }
        return StepResult(call, Status.SENT_UNVERIFIED, "samsung_ws")
    }

    override suspend fun setMute(on: Boolean): StepResult? {
        val call = ToolCall("mute", jsonOf("on" to on))
        if (!upnp || power != "on") return StepResult(call, Status.UNSUPPORTED, "upnp", "no UPnP")
        muted = on
        return ok("upnp", call)
    }

    override suspend fun getMute(): Boolean? = if (power != "on" || !upnp) null else muted
}

/** Records ops and reports caps (port of FakeExecutor). */
class FakeExecutor(
    val caps: Map<String, Boolean> = mapOf("kbd" to true, "mouse" to true, "consumer" to true, "cec" to true,
        "ir_tx" to false, "wol" to false),
    val fail: Map<String, String> = emptyMap(),
) : ExecutorPort {
    val calls = mutableListOf<Pair<String, JsonObject>>()

    override suspend fun call(op: String, args: JsonObject, ttlMs: Int): ExecReply {
        calls += op to args
        fail[op]?.let { return ExecReply(false, err = it, msg = "fake failure") }
        if (op == "hid.seq") return ExecReply(true, jsonOf("sent" to ((args["keys"] as? JsonArray)?.size ?: 0)))
        return ExecReply(true)
    }

    override suspend fun capabilities(): Map<String, Boolean> = caps
}
