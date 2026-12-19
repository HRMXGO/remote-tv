package app.remotetv.shared.core

import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import app.remotetv.shared.bool
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs
import app.remotetv.shared.str
import app.remotetv.shared.tv.ConnState
import app.remotetv.shared.tv.SamsungTv
import app.remotetv.shared.tv.Wol

/** Power on / off / landing (plan 6.6); port of hub/remotetv/core/power.py.
 *  On the phone, WoL is sent by the phone (driver.wakeOnLan); CEC and IR come from the gadget. */
class PowerSequencer(private val r: ChannelRouter) {
    private val p get() = r.p
    /** Invoked when wake signals went out and control readiness still needs background boot relinking. */
    var onWakeNeedsRelink: (() -> Unit)? = null
    /** Redacted timing hook for wake milestones (wake_verified, wake_ready). */
    var onTiming: ((event: String, elapsedMs: Long, detail: String) -> Unit)? = null

    private enum class PreWakeBaseline { REACHABLE_ON, OBSERVED_OFFLINE, UNKNOWN }

    private suspend fun state(): TVState {
        val st = guarded(3000, { TVState() }) { r.driver.getState() }
        r.state.applyTvState(st)
        return st
    }

    /** 'WebSocket session answers a request' (4.4, candidate strong). Never raises a pairing prompt. */
    private suspend fun wsAnswers(): Boolean {
        val d = r.driver
        if (d.connectionState == ConnState.CONNECTED) return true
        val ok = guarded(4000, { false }) {
            if (d is SamsungTv) d.connectSaved()
            else if (!d.paired) false
            else { d.prewarm(); d.connectionState == ConnState.CONNECTED }
        }
        return ok && d.connectionState == ConnState.CONNECTED
    }

    private suspend fun verifyOn(ctx: ExecContext, baseline: PreWakeBaseline, timeoutMs: Long): String? {
        val deadline = monoMs() + timeoutMs
        var seenOffline = (baseline == PreWakeBaseline.OBSERVED_OFFLINE)
        var lastWsTry = 0L
        while (monoMs() < deadline) {
            ctx.check()
            val st = state()
            if (st.power == "standby" || st.power == "off" || st.power == null) {
                seenOffline = true
            } else if (st.power == "on") {
                if (st.evidence["power"] == "strong") return "strong power evidence from the TV"
                if (seenOffline) {
                    r.state.set("power", "on", "transition", "strong")
                    return "TV started answering after the wake signal"
                }
                // Unknown or already-reachable baseline with weak REST: never invent a transition;
                // require an authenticated remote-control session.
                val now = monoMs()
                if (lastWsTry == 0L || now - lastWsTry >= 1_000L) {
                    lastWsTry = now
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

    private fun wolDelivered(w: StepResult?): Boolean =
        w != null && (w.status == Status.SENT_UNVERIFIED || w.status == Status.VERIFIED) && w.data["delivered"].bool != false

    private fun shouldUseFastDisconnected(call: ToolCall): Boolean {
        if (call.args["mode"].str == "disconnected") return true
        return r.driver.connectionState != ConnState.CONNECTED &&
            r.state.get("power") == null &&
            !r.driver.hasObservedStandby
    }

    suspend fun powerOn(call: ToolCall, ctx: ExecContext): StepResult {
        val t0 = monoMs()
        val fastDisconnected = shouldUseFastDisconnected(call)
        val baseline: PreWakeBaseline
        val standbyStrong: Boolean
        val sent = mutableListOf<String>()
        if (!fastDisconnected) {
            val st = state()
            if (st.power == "on" && st.evidence["power"] == "strong") {
                return StepResult(call, Status.VERIFIED, null, "TV is already on",
                    jsonOf("power_verified" to true, "control_ready" to (r.driver.connectionState == ConnState.CONNECTED)))
            }
            if (st.power == "on" && wsAnswers()) {
                r.state.set("power", "on", "samsung_ws", "strong")
                return StepResult(call, Status.VERIFIED, "samsung_ws", "TV is already on",
                    jsonOf("power_verified" to true, "control_ready" to true))
            }
            baseline = if (st.power == "on") PreWakeBaseline.REACHABLE_ON else PreWakeBaseline.OBSERVED_OFFLINE
            standbyStrong = (st.power == "standby" || st.power == "off") && st.evidence["power"] == "strong"
            // Network standby: the driver sends the power key only if the TV itself just said "standby"
            // over REST, so it can only turn it on. First, so a WoL that works can't race a toggle.
            val k = guarded(6000, { null }) { r.driver.powerKeyIfStandby() }
            if (k != null && k.status == Status.SENT_UNVERIFIED) sent += "samsung_ws"
        } else {
            // Fast disconnected ON: send saved-target WoL immediately before any REST/UPnP/WS wait,
            // never follow a WoL burst with a racing toggle, and never invent an offline baseline.
            baseline = PreWakeBaseline.UNKNOWN
            standbyStrong = false
        }
        // Harmless signals that don't touch the input (WoL never turns a TV off).
        val w = guarded(3000, { null }) { r.driver.wakeOnLan() }
        if (wolDelivered(w)) sent += "wol"
        if (r.hasCap("wol")) for (mac in r.cfg.tvMacs.mapNotNull { Wol.normalizeMac(it) }.distinct()) {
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
        if (sent.isEmpty() && !cecHeld) {
            val detail = when {
                w != null && w.status == Status.FAILED && w.detail.isNotBlank() ->
                    "No wake signal could be sent (${w.detail}). $NOT_ON"
                else -> "No wake signal could be sent (the TV's MAC isn't known). $NOT_ON"
            }
            return StepResult(call, Status.FAILED, null, detail,
                jsonOf("sent" to sent, "hint" to HINT_POWER_ON_WITH_MOBILE, "power_verified" to false, "control_ready" to false))
        }
        if (sent.isNotEmpty()) r.driver.noteFreshBootEvidence()
        var ev = verifyOn(ctx, baseline, p.wake.evidenceTimeoutMs)
        if (ev == null && cecHeld) {
            val confirm = ctx.confirm
                ?: return StepResult(call, Status.NEEDS_CONFIRMATION, null, "TV did not answer; open the app to confirm a CEC wake")
            val ans = confirm("I can't tell whether the TV is on. Wake it anyway? This may switch the TV to the gadget's input.")
            if (ans == true) {
                cecSent = cecWake()
                if (cecSent) {
                    sent += "cec"
                    r.driver.noteFreshBootEvidence()
                    ev = verifyOn(ctx, baseline, p.wake.evidenceTimeoutMs)
                }
            } else {
                return StepResult(call, Status.CANCELLED, null, "Not woken", jsonOf("reason" to "user"))
            }
        }
        if (ev == null) {
            if (sent.isNotEmpty()) onWakeNeedsRelink?.invoke()
            return StepResult(call, Status.FAILED, sent.firstOrNull(), NOT_ON,
                jsonOf("sent" to sent, "hint" to HINT_POWER_ON_WITH_MOBILE, "power_verified" to false, "control_ready" to false))
        }
        val channel = sent.firstOrNull()
        onTiming?.invoke("wake_verified", monoMs() - t0, channel ?: "wake")
        val wsOk = waitWs(ctx)
        if (wsOk) onTiming?.invoke("wake_ready", monoMs() - t0, channel ?: "wake")
        else onWakeNeedsRelink?.invoke()
        val effectiveLanding = if (cecSent && p.landing == "leave") "home" else p.landing
        val landing = if (effectiveLanding != "leave") {
            ctx.sleep(p.wake.uiReadyMs)
            land(ctx, forceHome = cecSent)
        } else ""
        val detail = "TV is on" + (if (wsOk) "" else " (remote-control session not ready yet)") + (if (landing.isNotEmpty()) "; $landing" else "")
        return StepResult(call, Status.VERIFIED, channel, detail,
            jsonOf("sent" to sent, "evidence" to ev, "elapsed_ms" to (monoMs() - t0),
                "power_verified" to true, "control_ready" to wsOk))
    }

    private suspend fun waitWs(ctx: ExecContext): Boolean {
        val d = r.driver
        if (d.connectionState == ConnState.CONNECTED) {
            r.state.channels["samsung_ws"] = ConnState.CONNECTED
            return true
        }
        if (!d.paired || d.connectionState in setOf(ConnState.DENIED, ConnState.UNAUTHORIZED, ConnState.CERT_MISMATCH)) {
            return false
        }
        val deadline = monoMs() + p.wake.wsWaitMs
        while (monoMs() < deadline) {
            ctx.check()
            if (wsAnswers()) { r.state.channels["samsung_ws"] = ConnState.CONNECTED; return true }
            if (d.connectionState in setOf(ConnState.DENIED, ConnState.UNAUTHORIZED, ConnState.CERT_MISMATCH)) return false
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
