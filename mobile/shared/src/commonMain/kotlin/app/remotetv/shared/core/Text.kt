package app.remotetv.shared.core

import app.remotetv.shared.KeyboardState
import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.ToolCall
import app.remotetv.shared.bool
import app.remotetv.shared.int
import app.remotetv.shared.jsonOf
import app.remotetv.shared.str
import kotlinx.coroutines.sync.withLock

/** Keyboard sessions and text entry (plan 6.9); port of hub/remotetv/core/text.py.
 *  network_text: whole string via the TV's SendInputString on each revision.
 *  hid_typing: longest-common-prefix diff -> Backspaces + typed rest, via the gadget's hid.seq
 *  in batches of <= 64 keys, US layout table held in the brain. */
class KbdSession(
    val id: String, var method: String, var reason: String, var trigger: String = "user",
    var open: Boolean = true, var lastRev: Int = -1, var typed: String = "", var secret: Boolean = false,
)

class KeyboardManager(private val r: ChannelRouter) {
    private val sessions = LinkedHashMap<String, KbdSession>()
    private var nextId = 1
    val forced: String? = r.cfg.textMethod

    fun available(): List<String> = buildList { add("network_text"); if (r.hasCap("kbd")) add("hid_typing") }

    fun choose(): Pair<String, String> = when {
        forced == "network_text" || forced == "hid_typing" -> forced to "set in the config"
        r.hasCap("kbd") -> "hid_typing" to "USB keyboard reaches any focused field"
        else -> "network_text" to "no gadget keyboard; uses the TV's on-screen keyboard"
    }

    fun open(trigger: String = "user"): KbdSession {
        val (m, why) = choose()
        val s = KbdSession("k${nextId++}", m, why, trigger)
        sessions[s.id] = s
        while (sessions.size > 20) sessions.remove(sessions.keys.first())
        return s
    }

    fun latest(): KbdSession? = sessions.values.lastOrNull { it.open }

    fun setMethod(method: String): KbdSession = setMethod(latest() ?: open(), method)

    fun setMethod(s: KbdSession, method: String): KbdSession {
        when {
            method == "auto" -> { val (m, why) = choose(); s.method = m; s.reason = why }
            method in available() -> { s.method = method; s.reason = "chosen on the phone" }
            else -> s.reason = "$method is not available"
        }
        s.typed = ""
        return s
    }

    /** Same fields as the hub's `kbd.state` body. */
    fun state(s: KbdSession) = KeyboardState(s.open, s.id, s.method, s.reason, s.trigger,
        if (s.method == "hid_typing") US_CHARSET else "any", MAX_LEN)

    suspend fun applyRevision(s: KbdSession, rev: Int, text: String, submit: Boolean, clearFirst: Boolean,
                              ctx: ExecContext): StepResult {
        val call = ToolCall("type_text", jsonOf("text" to (if (s.secret) "<secret>" else text), "submit" to submit))
        if (rev <= s.lastRev) return StepResult(call, Status.CANCELLED, null, "superseded", jsonOf("reason" to "superseded"))
        s.lastRev = rev
        if (text.length > MAX_LEN) return StepResult(call, Status.FAILED, null, "text longer than $MAX_LEN")
        return if (s.method == "hid_typing") hid(s, text, submit, clearFirst, ctx, call) else network(text, submit, ctx, call)
    }

    private suspend fun network(text: String, submit: Boolean, ctx: ExecContext, call: ToolCall): StepResult {
        val res = r.inLane(ctx) {
            guarded(10_000, { StepResult(call, Status.FAILED, "samsung_ws", errText(it)) }) { r.driver.sendText(text, submit) }
        }
        val ok = res.status == Status.VERIFIED || res.status == Status.SENT_UNVERIFIED
        return StepResult(call, res.status, res.channel ?: "samsung_ws", res.detail,
            jsonOf("typed" to (if (ok) text.length else 0), "of" to text.length))
    }

    private suspend fun hid(s: KbdSession, text: String, submit: Boolean, clearFirst: Boolean, ctx: ExecContext,
                            call: ToolCall): StepResult {
        val bad = text.filter { it !in US_LAYOUT }.toSet().sorted()
        if (bad.isNotEmpty()) return StepResult(call, Status.FAILED, "hid",
            if (s.secret) "can't type some of these characters with the USB keyboard"   // never echo a secret
            else "can't type '${bad.joinToString("")}' with the USB keyboard")
        val keys = mutableListOf<Pair<Int, Int>>()
        if (clearFirst) { repeat(MAX_LEN) { keys += BACKSPACE }; s.typed = "" }
        var common = 0
        for ((a, b) in s.typed.zip(text)) { if (a != b) break; common++ }
        repeat(s.typed.length - common) { keys += BACKSPACE }
        for (c in text.substring(common)) keys += US_LAYOUT.getValue(c)
        if (submit) keys += ENTER
        val nBack = (if (clearFirst) MAX_LEN else 0) + s.typed.length - common
        var delivered = 0
        for (batch in keys.chunked(64)) {
            ctx.check()
            val args = jsonOf("iface" to "kbd", "keys" to batch.map { listOf(it.first, it.second) }, "interval_ms" to 8)
            val o = if (ctx.holdLane) r.execCall("hid.seq", args, 5000) else r.lane.withLock { r.execCall("hid.seq", args, 5000) }
            val sent = o.r["sent"].int ?: if (o.ok) batch.size else 0
            delivered += sent
            if (!o.ok || sent < batch.size) {
                account(s, text, common, nBack, delivered)
                val n = typedChars(text, common, nBack, delivered)
                val status = if (o.provable && delivered == 0) Status.FAILED else Status.SENT_UNVERIFIED
                return StepResult(call, status, "hid", "typed $n of ${text.length}: ${o.code}", jsonOf("typed" to n, "of" to text.length))
            }
        }
        s.typed = if (submit) "" else text
        return StepResult(call, Status.SENT_UNVERIFIED, "hid", "", jsonOf("typed" to text.length, "of" to text.length))
    }

    private fun typedChars(text: String, common: Int, nBack: Int, delivered: Int): Int =
        if (delivered <= nBack) 0 else common + minOf(text.length - common, delivered - nBack)

    private fun account(s: KbdSession, text: String, common: Int, nBack: Int, delivered: Int) {
        s.typed = if (delivered <= nBack) s.typed.substring(0, maxOf(0, s.typed.length - delivered))
        else text.substring(0, typedChars(text, common, nBack, delivered))
    }

    /** type_text tool: a one-shot text session using the method in force. */
    suspend fun typeOnce(call: ToolCall, ctx: ExecContext): StepResult {
        val s = open("flow")
        val text = call.args["text"].str ?: ""
        val res = applyRevision(s, 0, text, call.args["submit"].bool == true, false, ctx)
        s.open = false
        return StepResult(call, res.status, res.channel, res.detail, res.data)
    }

    companion object {
        const val SHIFT = 0x02
        val BACKSPACE = 0 to 42
        val ENTER = 0 to 40
        const val MAX_LEN = 256
        val US_LAYOUT: Map<Char, Pair<Int, Int>> = buildMap {
            "abcdefghijklmnopqrstuvwxyz".forEachIndexed { i, c -> put(c, 0 to 4 + i); put(c.uppercaseChar(), SHIFT to 4 + i) }
            "1234567890".forEachIndexed { i, c -> put(c, 0 to 30 + i) }
            "!@#$%^&*()".forEachIndexed { i, c -> put(c, SHIFT to 30 + i) }
            mapOf(' ' to 44, '-' to 45, '=' to 46, '[' to 47, ']' to 48, '\\' to 49, ';' to 51, '\'' to 52, '`' to 53,
                ',' to 54, '.' to 55, '/' to 56).forEach { (c, u) -> put(c, 0 to u) }
            mapOf('_' to 45, '+' to 46, '{' to 47, '}' to 48, '|' to 49, ':' to 51, '"' to 52, '~' to 53,
                '<' to 54, '>' to 55, '?' to 56).forEach { (c, u) -> put(c, SHIFT to u) }
        }
        /** Every character [US_LAYOUT] types, sorted (the hub's US_CHARSET). */
        val US_CHARSET: String = US_LAYOUT.keys.sorted().joinToString("")
    }
}
