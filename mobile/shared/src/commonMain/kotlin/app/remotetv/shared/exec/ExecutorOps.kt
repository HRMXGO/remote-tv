package app.remotetv.shared.exec

import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.ToolCall
import app.remotetv.shared.core.ExecReply
import app.remotetv.shared.core.ExecutorPort
import app.remotetv.shared.int
import app.remotetv.shared.jsonOf
import app.remotetv.shared.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Executor reply -> StepResult (plan 4.6, 4.7); port of executor_ops.to_step:
 * ok -> verified/sent_unverified; E_UNSUPPORTED -> unsupported; other not-delivered -> failed
 * (data.delivery = not_delivered: fallback allowed); ambiguous -> sent_unverified, detail "ambiguous: …".
 */
fun toStep(call: ToolCall, channel: String, res: ExecReply, verified: Boolean = false, detail: String = "",
           extra: Map<String, Any?> = emptyMap()): StepResult {
    val data = mutableMapOf<String, Any?>("delivery" to res.delivery, "r" to res.r)
    if (res.ok) {
        data.putAll(extra)
        return StepResult(call, if (verified) Status.VERIFIED else Status.SENT_UNVERIFIED, channel,
            detail.ifEmpty { "sent" }, jsonOf(*data.toList().toTypedArray()))
    }
    val err = res.err ?: "E_INTERNAL"
    data["err"] = err
    data.putAll(extra)
    val msg = "$err: ${res.msg ?: ""}".trim(':', ' ')
    val d = jsonOf(*data.toList().toTypedArray())
    return when {
        err == "E_UNSUPPORTED" -> StepResult(call, Status.UNSUPPORTED, channel, msg, d)
        res.delivery == "not_delivered" -> StepResult(call, Status.FAILED, channel, msg, d)
        else -> StepResult(call, Status.SENT_UNVERIFIED, channel, "ambiguous: $msg", d)
    }
}

/** High-level executor actions for the router; port of hub/remotetv/execclient/executor_ops.py. */
class ExecutorOps(val client: ExecutorPort) {
    private val empty = JsonObject(emptyMap())

    suspend fun hidKey(key: String, call: ToolCall? = null, ttlMs: Int = 1500): StepResult {
        val c = call ?: ToolCall("key", jsonOf("key" to key))
        val a = ExecKeymap.hidKey(key) ?: return StepResult(c, Status.UNSUPPORTED, "hid", "no HID mapping for $key")
        return toStep(c, "hid", client.call("hid.key", a, ttlMs))
    }

    suspend fun hidLongPress(key: String, holdMs: Int, call: ToolCall? = null): StepResult {
        val c = call ?: ToolCall("key", jsonOf("key" to key, "hold_ms" to holdMs))
        val a = ExecKeymap.hidKey(key) ?: return StepResult(c, Status.UNSUPPORTED, "hid", "no HID mapping for $key")
        val args = JsonObject(a + mapOf("action" to JsonPrimitive("down"), "hold_ms" to JsonPrimitive(holdMs)))
        return toStep(c, "hid", client.call("hid.key", args))
    }

    suspend fun hidMouse(dx: Int, dy: Int, wheel: Int = 0, click: Boolean = false, call: ToolCall? = null): StepResult {
        val c = call ?: ToolCall("pointer", jsonOf("dx" to dx, "dy" to dy))
        val a = jsonOf("dx" to dx, "dy" to dy, "wheel" to wheel, "buttons" to if (click) 1 else 0)
        return toStep(c, "hid", client.call("hid.mouse", a, 500))
    }

    /**
     * Turn the TV field from [typed] into [new] (plan 6.9). Returns (result, what is now on the TV).
     * Stops at the first failed batch; result data has `sent` and `total` key counts.
     */
    suspend fun hidType(typed: String, new: String, call: ToolCall? = null): Pair<StepResult, String> {
        val c = call ?: ToolCall("type_text", jsonOf("text" to new))
        val batches = try { ExecKeymap.typingBatches(typed, new) } catch (e: IllegalArgumentException) {
            return StepResult(c, Status.FAILED, "hid", e.message ?: "unsupported characters",
                jsonOf("delivery" to "not_delivered")) to typed
        }
        val (back, rest) = ExecKeymap.typingEdit(typed, new)
        val total = back + rest.length
        var sent = 0
        var res = ExecReply(true, empty, null, null, "done")
        for (b in batches) {
            val keys = JsonArray(b.map { (m, u) -> JsonArray(listOf(JsonPrimitive(m), JsonPrimitive(u))) })
            res = client.call("hid.seq", buildJsonObject { put("iface", "kbd"); put("keys", keys); put("interval_ms", 0) }, 5000)
            sent += res.r["sent"].int ?: (if (res.ok) b.size else 0)
            if (!res.ok) break
        }
        val keep = typed.length - minOf(sent, back)
        val onTv = typed.substring(0, keep) + (if (sent > back) rest.take(sent - back) else "")
        val progress = "typed $sent of $total keys"
        var step = toStep(c, "hid", res, detail = progress, extra = mapOf("sent" to sent, "total" to total))
        if (!res.ok) {
            var data = step.data
            if (sent > 0) data = JsonObject(data + ("delivery" to JsonPrimitive("partial")))
            step = step.copy(detail = "$progress; ${step.detail}", data = data)
        }
        return step to onTv
    }

    suspend fun irKey(key: String, call: ToolCall? = null, repeat: Int = 0): StepResult {
        val c = call ?: ToolCall("key", jsonOf("key" to key))
        val code = ExecKeymap.irCode(key) ?: return StepResult(c, Status.UNSUPPORTED, "ir", "no IR code for $key")
        return toStep(c, "ir", client.call("ir.tx", jsonOf("proto" to "samsung32", "code" to code, "repeat" to repeat)))
    }

    suspend fun cecClaim(): ExecReply =
        client.call("cec.claim", jsonOf("type" to "playback", "osd_name" to "Remote TV"), 5000)

    /** Plan 5.4 rule 1: claim, then the wake message (Image View On by default). */
    suspend fun cecWake(call: ToolCall? = null, opcode: Int = ExecKeymap.CEC_IMAGE_VIEW_ON): StepResult {
        val c = call ?: ToolCall("power", jsonOf("state" to "on"))
        val claim = cecClaim()
        if (!claim.ok && claim.err == "E_UNSUPPORTED") return toStep(c, "cec", claim)
        val params = if (opcode == ExecKeymap.CEC_USER_CONTROL_PRESSED) listOf(0x6D) else emptyList()
        val res = client.call("cec.tx", jsonOf("to" to ExecKeymap.CEC_TV, "opcode" to opcode, "params" to params), 5000)
        if (res.ok && opcode == ExecKeymap.CEC_USER_CONTROL_PRESSED) {
            client.call("cec.tx", jsonOf("to" to ExecKeymap.CEC_TV, "opcode" to ExecKeymap.CEC_USER_CONTROL_RELEASED), 5000)
        }
        return toStep(c, "cec", res)
    }

    /** Standby addressed to the TV (logical address 0), never broadcast (plan 6.6). */
    suspend fun cecStandby(call: ToolCall? = null): StepResult {
        val c = call ?: ToolCall("power", jsonOf("state" to "off"))
        return toStep(c, "cec", client.call("cec.tx", jsonOf("to" to ExecKeymap.CEC_TV, "opcode" to ExecKeymap.CEC_STANDBY), 5000))
    }

    /** "on" | "standby" | null. Only call when other evidence suggests the TV is on (5.4 rule 3). */
    suspend fun cecPowerStatus(): String? {
        val res = client.call("cec.tx", jsonOf("to" to ExecKeymap.CEC_TV, "opcode" to ExecKeymap.CEC_GIVE_POWER_STATUS,
            "reply_opcode" to ExecKeymap.CEC_REPORT_POWER_STATUS, "timeout_ms" to 1000), 5000)
        if (!res.ok) return null
        val reply = res.r["reply"] as? JsonObject ?: return null
        val p = (reply["params"] as? JsonArray)?.firstOrNull().int ?: return null
        return ExecKeymap.CEC_POWER_STATUS[p]
    }

    suspend fun usbState(): String? {
        val res = client.call("status.get", empty)
        return if (res.ok) (res.r["usb"] as? JsonObject)?.get("state").str else null
    }

    /**
     * Executor health: the gadget's `sys.health` (ESP32-S3 firmware), falling back to the Pi
     * executor's `status.get` when `sys.health` is unsupported. Null if unreachable.
     */
    suspend fun health(): JsonObject? {
        val h = client.call("sys.health", empty)
        if (h.ok) return h.r
        if (h.err != "E_UNSUPPORTED" && h.err != "E_PROTO" && h.err != "E_BAD_ARG") return null
        return client.call("status.get", empty).let { if (it.ok) it.r else null }
    }
}
