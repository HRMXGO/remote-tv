package app.remotetv.shared.core

import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs

/** Power on / off / landing (plan 6.6); port of hub/remotetv/core/power.py.
 *  On the phone, WoL is sent by the phone (driver.wakeOnLan); CEC and IR come from the gadget. */
class PowerSequencer(private val r: ChannelRouter) {
    private val p get() = r.p

    private suspend fun state(): TVState {
        val st = guarded(3000, { TVState() }) { r.driver.getState() }
        r.state.applyTvState(st)
        return st
    }

    /** 'WebSocket session answers a request' (4.4, candidate strong). Never raises a pairing prompt. */
    private suspend fun wsAnswers(): Boolean {
        val ok = guarded(3000, { false }) { r.driver.prewarm(); true }
        if (!ok) return false
        return r.driver.connectionState == "connected"
    }

    private suspend fun verifyOn(ctx: ExecContext, wasReachable: Boolean, timeoutMs: Long): String? {
        val deadline = monoMs() + timeoutMs
        var triedWs = false
        while (monoMs() < deadline) {
            ctx.check()
            val st = state()
            if (st.power == "on") {
                if (st.evidence["power"] == "strong") return "strong power evidence from the TV"
                if (!wasReachable) {
                    r.state.set("power", "on", "transition", "strong")
                    return "TV started answering after the wake signal"
                }
                if (!triedWs) {
                    triedWs = true
                    if (wsAnswers()) {
                        r.state.set("power", "on", "samsung_ws", "strong")
                        return "remote-control session answers"
                    }
                }
            }
            ctx.sleep(p.wake.pollMs)
        }
        return null
    }

    private suspend fun cecWake(): Boolean = r.cec(CEC_IMAGE_VIEW_ON).ok

    suspend fun powerOn(call: ToolCall, ctx: ExecContext): StepResult {
        val t0 = monoMs()
        val st = state()
        if (st.power == "on" && st.evidence["power"] == "strong") return StepResult(call, Status.VERIFIED, null, "TV is already on")
        if (st.power == "on" && wsAnswers()) {
            r.state.set("power", "on", "samsung_ws", "strong")
            return StepResult(call, Status.VERIFIED, "samsung_ws", "TV is already on")
        }
        val wasReachable = st.power == "on"
        val standbyStrong = (st.power == "standby" || st.power == "off") && st.evidence["power"] == "strong"
        val sent = mutableListOf<String>()
        // Network standby: the driver sends the power key only if the TV itself just said "standby"
        // over REST, so it can only turn it on. First, so a WoL that works can't race a toggle.
        val k = guarded(6000, { null }) { r.driver.powerKeyIfStandby() }
        if (k != null && k.status == Status.SENT_UNVERIFIED) sent += "samsung_ws"
        // First burst: harmless signals that don't touch the input (WoL never turns a TV off).
        val w = guarded(3000, { null }) { r.driver.wakeOnLan() }
        if (w != null && w.status != Status.FAILED) sent += "wol"
        if (r.hasCap("wol")) for (mac in r.cfg.tvMacs) {
            val o = r.execCall("wol.tx", jsonOf("mac" to mac, "count" to 3, "interval_ms" to 100))
            if (o.ok && "wol" !in sent) sent += "wol"
        }
        if (p.irEnabled && p.irDiscreteOn == "proven" && r.hasCap("ir_tx")) {
            if (r.execCall("ir.tx", jsonOf("proto" to "samsung32", "code" to IR_DISCRETE_ON, "repeat" to 0)).ok) sent += "ir"
        }
        // CEC wake: now if it can't move the input or standby is strong; otherwise held.
        var cecHeld = false
        var cecSent = false
        if (r.hasCap("cec")) {
            if (p.cecIvoInputEffect == "none" || standbyStrong) {
                cecSent = cecWake(); if (cecSent) sent += "cec"
            } else cecHeld = true
        }
        if (sent.isEmpty() && !cecHeld)
            return StepResult(call, Status.FAILED, null, "No wake signal could be sent (the TV's MAC isn't known). $NOT_ON",
                jsonOf("sent" to sent, "hint" to HINT_POWER_ON_WITH_MOBILE))
        var ev = verifyOn(ctx, wasReachable, p.wake.evidenceTimeoutMs)
        if (ev == null && cecHeld) {
            val confirm = ctx.confirm
                ?: return StepResult(call, Status.NEEDS_CONFIRMATION, null, "TV did not answer; open the app to confirm a CEC wake")
            val ans = confirm("I can't tell whether the TV is on. Wake it anyway? This may switch the TV to the gadget's input.")
            if (ans == true) {
                cecSent = cecWake()
                if (cecSent) { sent += "cec"; ev = verifyOn(ctx, wasReachable, p.wake.evidenceTimeoutMs) }
            } else {
                return StepResult(call, Status.CANCELLED, null, "Not woken", jsonOf("reason" to "user"))
            }
        }
        if (ev == null)
            return StepResult(call, Status.FAILED, sent.firstOrNull(), NOT_ON,
                jsonOf("sent" to sent, "hint" to HINT_POWER_ON_WITH_MOBILE))
        val channel = sent.firstOrNull()
        val wsOk = waitWs(ctx)
        ctx.sleep(p.wake.uiReadyMs)
        val landing = land(ctx, forceHome = cecSent)
        val detail = "TV is on" + (if (wsOk) "" else " (remote-control session not ready yet)") + (if (landing.isNotEmpty()) "; $landing" else "")
        return StepResult(call, Status.VERIFIED, channel, detail,
            jsonOf("sent" to sent, "evidence" to ev, "elapsed_ms" to (monoMs() - t0)))
    }

    private suspend fun waitWs(ctx: ExecContext): Boolean {
        val deadline = monoMs() + p.wake.wsWaitMs
        while (monoMs() < deadline) {
            ctx.check()
            if (wsAnswers()) { r.state.channels["samsung_ws"] = "connected"; return true }
            ctx.sleep(500)
        }
        r.state.channels["samsung_ws"] = "down"
        return false
    }

    private suspend fun land(ctx: ExecContext, forceHome: Boolean): String {
        var policy = p.landing
        if (forceHome && policy == "leave") policy = "home"
        if (policy == "home") {
            val k = r.inLane(ctx) { r.keyTap("home") }
            return if (k.status == Status.SENT_UNVERIFIED) "went Home" else "landing Home failed: ${k.detail}"
        }
        if (policy.startsWith("app:")) return r.execute(ToolCall("launch_app", jsonOf("app" to policy.substring(4))), ctx).detail
        val last = r.state.get("app") as String?
        if (policy == "last_app" && last != null) return r.execute(ToolCall("launch_app", jsonOf("app" to last)), ctx).detail
        return ""
    }

    suspend fun powerOff(call: ToolCall, ctx: ExecContext): StepResult {
        val sent = mutableListOf<String>()
        if (r.hasCap("cec") && r.cec(CEC_STANDBY).ok) sent += "cec"
        if (sent.isEmpty() && p.irEnabled && r.hasCap("ir_tx")) {
            if (r.execCall("ir.tx", jsonOf("proto" to "samsung32", "code" to IR_DISCRETE_OFF, "repeat" to 0)).ok) sent += "ir"
        }
        if (sent.isEmpty()) {
            // Only the network power key is left: a toggle. Send it only with strong "on" evidence.
            val st = state()
            var strong = st.power == "on" && st.evidence["power"] == "strong"
            if (!strong && st.power == "on" && wsAnswers()) strong = true
            if (!strong) {
                if (st.power == null && ctx.confirm == null)
                    return StepResult(call, Status.NEEDS_CONFIRMATION, null, "TV looks off already; open the app to send the power key")
                val q = if (st.power == null)
                    "The TV doesn't seem to be on. The power key toggles, so it might turn the TV on. Send it anyway?"
                else "I can't confirm the TV is on, and the power key toggles. Send it anyway?"
                val ans = ctx.confirm?.invoke(q)
                if (ans != true) {
                    if (ans == null) return StepResult(call, Status.NEEDS_CONFIRMATION, null, q)
                    return StepResult(call, Status.CANCELLED, null, "Power key not sent", jsonOf("reason" to "user"))
                }
            }
            val k = r.inLane(ctx) { r.keyTap("power") }
            if (k.status != Status.SENT_UNVERIFIED) return StepResult(call, k.status, k.channel, k.detail)
            sent += k.channel ?: "samsung_ws"
        }
        // Verification needs a strong standby signal; REST going quiet is weak.
        ctx.sleep(300)
        val st = state()
        if ((st.power == "standby" || st.power == "off") && st.evidence["power"] == "strong")
            return StepResult(call, Status.VERIFIED, sent[0], "TV is off")
        r.state.set("power", st.power ?: "standby", "hub_command", "weak")
        return StepResult(call, Status.SENT_UNVERIFIED, sent[0], "Sent power off")
    }

    companion object {
        /** Power-on failed on every path: what the user can do (same text as the hub). */
        const val NOT_ON = "The TV didn't turn on. Use its remote this time. So this remote can turn it on next time: " +
            "on the TV, open Settings > General > Network > Expert Settings and turn on Power On with Mobile."
        const val HINT_POWER_ON_WITH_MOBILE = "power_on_with_mobile"
        const val IR_DISCRETE_ON = "0xE0E09966"
        const val IR_DISCRETE_OFF = "0xE0E019E6"
        const val CEC_IMAGE_VIEW_ON = 0x04
        const val CEC_STANDBY = 0x36
    }
}
