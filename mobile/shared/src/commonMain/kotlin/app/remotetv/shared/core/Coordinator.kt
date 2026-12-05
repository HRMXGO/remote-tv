package app.remotetv.shared.core

import app.remotetv.shared.AppInfo
import app.remotetv.shared.BrainPrompt
import app.remotetv.shared.KeyboardState
import app.remotetv.shared.Outcome
import app.remotetv.shared.Status
import app.remotetv.shared.StepOutcome
import app.remotetv.shared.StepResult
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import app.remotetv.shared.bool
import app.remotetv.shared.int
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs
import app.remotetv.shared.str
import app.remotetv.shared.wallMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random

/** What the coordinator needs from the Tier 2 planner (implemented over ai.LocalPlanner). */
interface NlPlanner {
    /** Model names in chain order (for caps / UI). */
    val models: List<String>
    /** Plan; returns calls (possibly one ask_user, with `confirmation` for risk confirmations). */
    suspend fun plan(text: String, state: TVState, apps: List<AppInfo>): PlanOutput
    fun remember(text: String, calls: List<ToolCall>) {}
    fun confirm(id: String): List<ToolCall>? = null
    fun cancel(id: String) {}
}

data class PlanOutput(
    val calls: List<ToolCall>,
    /** null = ready; FAILED / CANCELLED = no plan (message is user-facing). */
    val failure: Status? = null,
    val message: String = "",
    val provider: String? = null,
)

/**
 * Phone coordinator: Tier 0 keys with press-and-hold, tools from buttons, text, and the NL
 * pipeline Tier 1 -> Tier 2 -> validate -> dispatch (4.3, 4.7, 4.8, 6.3, 6.12).
 * Port of hub/remotetv/core/coordinator.py without the hub's session/WebSocket layer
 * (one phone = one brain; addendum 01 §4).
 */
class Coordinator(
    private val r: ChannelRouter,
    private val kbd: KeyboardManager,
    private val state: StateStore,
    private val catalog: Catalog,
    var planner: NlPlanner?,
    private val scope: CoroutineScope,
    private val emitOutcome: (Outcome) -> Unit = {},
    private val emitPrompt: (BrainPrompt) -> Unit = {},
) {
    private class Hold(val key: String, val started: Long, var lastRefresh: Long, var credits: Int = 2, var count: Int = 1) {
        var job: Job? = null
        val ended = CompletableDeferred<Unit>()
    }

    private class NLRun(val utt: String, val ctx: ExecContext, val holder: CompletableDeferred<Outcome>) {
        var promptId: String? = null
        var plannerJob: Job? = null
    }

    private val holds = mutableMapOf<String, Hold>()
    private val nlLock = Mutex()
    private var nlActive: NLRun? = null
    private var nlWaiting = 0
    private var runningSeq: NLRun? = null
    private val prompts = mutableMapOf<String, CompletableDeferred<String>>()
    private val promptResults = mutableMapOf<String, CompletableDeferred<Outcome>>()
    private var context: RecentContext? = null
    private var promptSeq = 1

    private class RecentContext(val ts: Long, val calls: List<ToolCall>, val understood: String, val undo: Pair<List<ToolCall>, String>?)

    var promptTimeoutMs = PROMPT_MS

    // ---- helpers ----------------------------------------------------------------------
    private fun newId(): String = "r" + wallMs().toString(36) + Random.nextInt(0, 1 shl 20).toString(36)

    private fun outcome(id: String, source: String, input: String, r: StepResult, t0: Long): Outcome =
        Outcome(id, source, input, r.status, r.channel, r.detail, data = r.data, elapsedMs = monoMs() - t0)

    private fun finish(o: Outcome): Outcome { emitOutcome(o); return o }

    /** A Tier 0 key cancels a running NL sequence (4.8), unless it is waiting on a prompt. */
    fun preempt() {
        val run = runningSeq ?: return
        if (run.promptId == null && !run.ctx.isCancelled) {
            run.ctx.cancel("preempted")
            run.plannerJob?.cancel()
        }
    }

    private fun ctx(origin: String, text: String = ""): ExecContext {
        lateinit var c: ExecContext
        c = ExecContext(origin = origin, text = text, confirm = { q -> prompt(q, listOf("Yes", "No"), c) == "yes" })
        return c
    }

    // ---- Tier 0 keys --------------------------------------------------------------------
    suspend fun key(raw: String): Outcome = keyPress(raw, "tap", null)

    suspend fun keyDown(raw: String, holdId: String): Outcome = keyPress(raw, "down", holdId)

    fun keyHold(holdId: String) {
        holds[holdId]?.let { it.credits = 2; it.lastRefresh = monoMs() }
    }

    suspend fun keyUp(holdId: String): Outcome {
        val n = holds[holdId]?.count ?: 0
        endHold(holdId)
        return finish(Outcome(newId(), "key", "up", Status.SENT_UNVERIFIED, null, "",
            data = jsonOf("repeats" to maxOf(0, n - 1), "taps" to n)))
    }

    private suspend fun keyPress(raw: String, action: String, holdId: String?): Outcome {
        val id = newId()
        val t0 = monoMs()
        if (raw == "power" || raw == "power_on" || raw == "power_off") {
            val st = mapOf("power" to "toggle", "power_on" to "on", "power_off" to "off").getValue(raw)
            preempt()
            val res = safeExec(ToolCall("power", jsonOf("state" to st)), ctx("tier0"))
            return finish(outcome(id, "key", raw, res, t0))
        }
        val key = Keys.normalize(raw)
            ?: return finish(Outcome(id, "key", raw, Status.FAILED, null, "unknown key '$raw'"))
        preempt()
        val res = r.lane.withLock { r.keyTap(key) }
        if (action == "down" && holdId != null && res.status == Status.SENT_UNVERIFIED) startHold(holdId, key)
        return finish(outcome(id, "key", raw, res, t0))
    }

    private fun startHold(holdId: String, key: String) {
        endHold(holdId)
        val now = monoMs()
        val h = Hold(key, now, now)
        holds[holdId] = h
        h.job = scope.launch { holdLoop(holdId, h) }
    }

    private fun endHold(holdId: String) {
        val h = holds.remove(holdId) ?: return
        h.ended.complete(Unit)
        h.job?.cancel()
    }

    private suspend fun holdLoop(holdId: String, h: Hold) {
        try {
            while (true) {
                delay(r.p.holdRepeatMs)
                val now = monoMs()
                if (now - h.started > HOLD_MAX_MS) break
                if (h.key == "volume_up" && h.count >= HOLD_MAX_VOLUP) break
                val since = now - h.lastRefresh
                if (since > HOLD_STALL_MS) break
                if (since > HOLD_CREDIT_EXPIRE_MS) h.credits = 0
                if (h.credits <= 0) continue
                h.credits--
                val res = r.lane.withLock {
                    if (h.ended.isCompleted) null else r.keyTap(h.key, pace = false)
                } ?: break
                h.count++
                if (res.status != Status.SENT_UNVERIFIED || "not resent" in res.detail) break
            }
        } finally {
            if (holds[holdId] === h) holds.remove(holdId)
        }
    }

    // ---- pointer --------------------------------------------------------------------
    suspend fun pointer(dx: Int, dy: Int, click: Boolean): Outcome {
        val id = newId()
        val t0 = monoMs()
        if (click) {
            val res = if (r.hasCap("mouse")) {
                val o = r.execCall("hid.mouse", jsonOf("dx" to 0, "dy" to 0, "wheel" to 0, "buttons" to 1), 500)
                StepResult(ToolCall("pointer"), if (o.ok) Status.SENT_UNVERIFIED else Status.FAILED, "hid", o.code)
            } else r.lane.withLock { r.keyTap("ok") }
            return finish(outcome(id, "key", "click", res, t0))
        }
        if (!r.hasCap("mouse")) {
            val res = guarded<StepResult?>(1000, { null }) { r.driver.movePointer(dx, dy) }
                ?: return Outcome(id, "key", "pointer", Status.UNSUPPORTED, null, "no pointer on this TV or gadget")
            return Outcome(id, "key", "pointer", res.status, res.channel, res.detail, elapsedMs = monoMs() - t0)
        }
        val o = r.execCall("hid.mouse", jsonOf("dx" to dx, "dy" to dy, "wheel" to 0, "buttons" to 0), 300)
        return Outcome(id, "key", "pointer", if (o.ok) Status.SENT_UNVERIFIED else Status.FAILED, "hid", o.code,
            elapsedMs = monoMs() - t0)
    }

    // ---- tools from buttons -------------------------------------------------------------
    suspend fun tool(name: String, args: JsonObject): Outcome {
        val id = newId()
        val t0 = monoMs()
        var call = ToolCall(name, args)
        if (name != "list_apps" && name != "get_state") {
            val v = PlanValidator.validate(listOf(call), "app", "", catalog, state.get("volume") as Int?, state.get("power") as String?)
            if (!v.ok) return finish(Outcome(id, "tool", name, Status.FAILED, null, v.errors.joinToString("; "),
                data = jsonOf("error" to if (v.errors.any { "unknown app" in it }) "E_NOT_FOUND" else "E_BAD_REQUEST")))
            call = v.calls[0]
        }
        if (name in setOf("press_keys", "launch_app", "power", "media_control")) preempt()
        val res = safeExec(call, ctx("app"))
        return finish(outcome(id, "tool", name, res, t0))
    }

    private suspend fun safeExec(call: ToolCall, ctx: ExecContext): StepResult = try {
        r.execute(call, ctx)
    } catch (c: Cancelled) {
        StepResult(call, Status.CANCELLED, null, "Cancelled", jsonOf("reason" to c.reason))
    }

    // ---- text -------------------------------------------------------------------------
    private var textSession: KbdSession? = null
    private var textRev = 0
    private val _keyboard = MutableStateFlow<KeyboardState?>(null)
    /** The phone's keyboard session: null before the first one, then its latest state. */
    val keyboard: StateFlow<KeyboardState?> = _keyboard.asStateFlow()

    private fun session(): KbdSession = textSession?.takeIf { it.open } ?: kbd.open().also { textSession = it; textRev = 0 }
    private fun publish(s: KbdSession): KeyboardState = kbd.state(s).also { _keyboard.value = it }

    /** Send the whole field content (each revision replaces the last; plan 6.9). [secret] (a password
     *  or PIN) keeps the text out of the outcome: input "<secret>", no detail echo, no counts. */
    suspend fun text(text: String, submit: Boolean, clearFirst: Boolean = false, secret: Boolean = false): Outcome {
        val id = newId()
        val t0 = monoMs()
        val s = session()
        s.secret = secret
        publish(s)                               // StateFlow skips an unchanged state
        val res = try {
            kbd.applyRevision(s, textRev++, text, submit, clearFirst, ctx("tier0"))
        } catch (c: Cancelled) {
            StepResult(ToolCall("type_text"), Status.CANCELLED, null, "Cancelled")
        }
        if (submit) { s.open = false; textSession = null; publish(s) }
        val o = outcome(id, "text", if (secret) "<secret>" else text, res, t0)
        return finish(if (secret) o.copy(data = JsonObject(emptyMap())) else o)
    }

    fun openKeyboard(): KeyboardState = publish(session())

    /** "auto" | "network_text" | "hid_typing"; one that isn't available leaves the method and says why. */
    fun setKeyboardMethod(method: String): KeyboardState = publish(kbd.setMethod(session(), method))

    fun closeKeyboard(): KeyboardState? {
        val s = textSession ?: return null
        s.open = false; textSession = null
        return publish(s)
    }

    fun textMethods(): List<String> = kbd.available()

    // ---- prompts ----------------------------------------------------------------------
    private suspend fun prompt(text: String, options: List<String>, ctx: ExecContext): String {
        val pid = "p_${promptSeq++}_${Random.nextInt(0, 0xffff).toString(16)}"
        val d = CompletableDeferred<String>()
        prompts[pid] = d
        val run = runningSeq
        run?.promptId = pid
        if (run != null) promptResults[pid] = run.holder
        try {
            emitPrompt(BrainPrompt(pid, text, options))
            val choice = withTimeoutOrNull(promptTimeoutMs) {
                while (!d.isCompleted) {
                    if (ctx.isCancelled) break
                    withTimeoutOrNull(100) { d.await() }
                }
                if (d.isCompleted) d.await() else null
            }
            if (choice != null) {
                val c = choice.trim().lowercase()
                return if (c in setOf("yes", "y", "ok", "confirm", "true", "1")) "yes"
                       else if (c in setOf("no", "n", "cancel", "false", "0")) "no" else choice
            }
            if (ctx.isCancelled) throw Cancelled(ctx.cancelReason)
            throw Cancelled("prompt_timeout")
        } finally {
            prompts.remove(pid)
            promptResults.remove(pid)
            if (run != null && run.promptId == pid) run.promptId = null
        }
    }

    /** Answer a prompt; returns the final outcome of the request that asked it. */
    suspend fun answer(promptId: String, option: String): Outcome {
        val d = prompts[promptId]
        val res = promptResults[promptId]
        if (d == null || d.isCompleted) return Outcome(newId(), "nl", option, Status.FAILED, null, "That question has expired")
        d.complete(option)
        return res?.let { withTimeoutOrNull(60_000) { it.await() } }
            ?: Outcome(newId(), "nl", option, Status.SENT_UNVERIFIED, null, "Answered")
    }

    fun cancel() {
        val run = nlActive ?: return
        run.ctx.cancel("user")
        run.plannerJob?.cancel()
    }

    // ---- natural language ---------------------------------------------------------------
    private fun tier1Ctx(): Tier1Context {
        val names = catalog.apps.associate { it.appId to it.name }
        val inputs = mutableMapOf<String, String>()
        for (i in r.cfg.inputs) for (n in listOf(i.port, i.label) + i.aliases) if (n.isNotEmpty()) inputs[n.lowercase()] = i.port
        return Tier1Context(apps = catalog.table(), appNames = names, inputs = inputs)
    }

    suspend fun request(text: String): Outcome {
        val id = newId()
        val t0 = monoMs()
        // Admission (4.8): one runs, one may wait; a new request replaces a run waiting on a prompt.
        val act = nlActive
        if (act != null) {
            if (act.promptId != null) act.ctx.cancel("superseded")
            else if (nlWaiting >= 1) return finish(Outcome(id, "nl", text, Status.FAILED, null, "Still working on the last request",
                data = jsonOf("error" to "E_BUSY")))
        }
        nlWaiting++
        try { nlLock.lock() } finally { nlWaiting-- }
        val resultHolder = CompletableDeferred<Outcome>()
        val run = NLRun(id, ctx("tier1", text), resultHolder)
        try {
            nlActive = run
            runningSeq = run
            val o = pipeline(id, text, run, 0, t0)
            resultHolder.complete(o)
            return finish(o)
        } catch (c: Cancelled) {
            val o = Outcome(id, "nl", text, Status.CANCELLED, null, "Cancelled", data = jsonOf("reason" to c.reason), elapsedMs = monoMs() - t0)
            resultHolder.complete(o)
            return finish(o)
        } finally {
            nlActive = null
            runningSeq = null
            if (state.running != null) { state.running = null; state.changed() }
            nlLock.unlock()
        }
    }

    private suspend fun pipeline(id: String, text: String, run: NLRun, depth: Int, t0: Long): Outcome {
        val ctx = run.ctx
        fun done(status: Status, msg: String, steps: List<StepOutcome> = emptyList(), tier: String? = null,
                 understood: String? = null, undoable: Boolean = false, prompt: app.remotetv.shared.BrainPrompt? = null,
                 vararg extra: Pair<String, Any?>): Outcome =
            Outcome(id, "nl", text, status, steps.lastOrNull()?.channel, msg, tier, steps, prompt,
                jsonOf(*extra.filter { it.second != null }.toTypedArray()), monoMs() - t0, understood, undoable)

        val m = Tier1.match(text, tier1Ctx())
        var tier = "tier1"
        var calls: List<ToolCall>
        var understood: String
        when {
            m != null && m.kind == "again" -> {
                val c = recentContext() ?: return done(Status.FAILED, "There's nothing recent to repeat", tier = tier)
                calls = c.calls; understood = "Again: " + c.understood
            }
            m != null && m.kind == "undo" -> {
                val c = recentContext()
                val u = c?.undo ?: return done(Status.UNSUPPORTED, "I can't undo the last action", tier = tier)
                calls = u.first; understood = u.second
            }
            m != null -> { calls = m.calls; understood = m.understood }
            else -> {
                ctx.origin = "tier2"
                val pl = planner
                if (pl == null || pl.models.isEmpty())
                    return done(Status.FAILED, "I couldn't turn that into a safe action (no on-device AI model is available)",
                        tier = null, extra = arrayOf("error" to "E_PROVIDER"))
                val job = scope.async { pl.plan(text, state.toTvState(), catalog.apps.toList()) }
                run.plannerJob = job
                val out = try {
                    withTimeout(PLAN_TIMEOUT_MS) { job.await() }
                } catch (e: TimeoutCancellationException) {
                    job.cancel()
                    return done(Status.FAILED, "The AI model took too long. Try again or rephrase", extra = arrayOf("error" to "E_PROVIDER"))
                } catch (e: CancellationException) {
                    if (ctx.isCancelled) return done(Status.CANCELLED, "Cancelled", extra = arrayOf("reason" to ctx.cancelReason))
                    throw e
                } catch (e: Exception) {
                    if (ctx.isCancelled) return done(Status.CANCELLED, "Cancelled", extra = arrayOf("reason" to ctx.cancelReason))
                    return done(Status.FAILED, "I couldn't turn that into a safe action", extra = arrayOf("error" to "E_PROVIDER"))
                }
                if (ctx.isCancelled) return done(Status.CANCELLED, "Cancelled", extra = arrayOf("reason" to ctx.cancelReason))
                tier = out.provider ?: "tier2"
                if (out.failure == Status.CANCELLED) return done(Status.CANCELLED, out.message.ifEmpty { "Cancelled" }, tier = tier, extra = arrayOf("reason" to "user"))
                if (out.failure != null) return done(Status.FAILED, out.message.ifEmpty { "I couldn't turn that into a safe action" }, tier = tier)
                calls = out.calls
                understood = calls.joinToString("; ") { summ(it) }.ifEmpty { "(nothing)" }
            }
        }
        val origin = if (tier == "tier1") "tier1" else "tier2"
        // Tier 1 never goes through the AI risk policy: still refuse to type secrets for the user
        // (6.11; deviation from the Python brain, which types "type my password ..." verbatim).
        if (tier == "tier1" && calls.any { c -> c.name == "type_text" && (app.remotetv.shared.ai.Risk.SECRET_PATTERN.containsMatchIn(text) ||
                app.remotetv.shared.ai.Risk.SECRET_PATTERN.containsMatchIn(c.args["text"].str ?: "")) })
            return done(Status.UNSUPPORTED, "PINs and passwords are typed only with the keyboard, never by the assistant", tier = tier)

        var confirmed = false
        // AI risk policy confirmation: ask_user carrying `confirmation`.
        val first = calls.singleOrNull()
        if (first != null && first.name == "ask_user" && first.args["confirmation"] is JsonObject) {
            val conf = first.args["confirmation"] as JsonObject
            val cid = conf["id"].str ?: ""
            val q = first.args["question"].str ?: "Go ahead?"
            val ans = try { prompt(q, listOf("Confirm", "Cancel"), run.ctx) } catch (c: Cancelled) {
                planner?.cancel(cid)
                return done(Status.CANCELLED, if (c.reason == "prompt_timeout") "No answer; cancelled" else "Cancelled", tier = tier, extra = arrayOf("reason" to c.reason))
            }
            if (ans != "yes") {
                planner?.cancel(cid)
                return done(Status.CANCELLED, "Cancelled. Nothing was changed.", tier = tier, extra = arrayOf("reason" to "user"))
            }
            calls = planner?.confirm(cid) ?: emptyList()
            if (calls.isEmpty()) return done(Status.FAILED, "That confirmation expired; please ask again", tier = tier)
            confirmed = true
            understood = calls.joinToString("; ") { summ(it) }
        }
        // ask_user from the model: one question, then re-plan with the answer.
        val only = calls.singleOrNull()
        if (only != null && only.name == "ask_user") {
            val q = only.args["question"].str ?: ""
            val opts = (only.args["options"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.take(6) ?: emptyList()
            if (depth > 0) return done(Status.NEEDS_CONFIRMATION, q, tier = tier, prompt = BrainPrompt("", q, opts))
            if (opts.isEmpty()) return done(if (q.isEmpty()) Status.FAILED else Status.UNSUPPORTED, q, tier = tier)
            val ans = try { prompt(q, opts, run.ctx) } catch (c: Cancelled) {
                return done(Status.CANCELLED, if (c.reason == "prompt_timeout") "No answer" else "Cancelled", tier = tier, extra = arrayOf("reason" to c.reason))
            }
            val answerText = if (ans == "yes") opts.firstOrNull() ?: ans else ans
            return pipeline(id, if (tier != "tier1") "$text — $answerText" else answerText, run, depth + 1, t0)
        }

        val v = PlanValidator.validate(calls, origin, text, catalog, state.get("volume") as Int?, state.get("power") as String?)
        if (!v.ok) {
            val msg = if (tier == "tier1" && v.errors.any { "unknown app" in it }) "I don't know that app"
                      else "I couldn't turn that into a safe action"
            return done(Status.FAILED, msg, tier = tier, understood = understood, extra = arrayOf("errors" to v.errors))
        }
        calls = v.calls
        if (tier != "tier1") understood = calls.joinToString("; ") { summ(it) }
        if (v.confirm.isNotEmpty() && !confirmed) {
            val q = v.confirm.joinToString(" ")
            val ans = try { prompt(q, listOf("Yes", "No"), run.ctx) } catch (c: Cancelled) {
                return done(Status.CANCELLED, if (c.reason == "prompt_timeout") "No answer; cancelled" else "Cancelled", tier = tier, understood = understood, extra = arrayOf("reason" to c.reason))
            }
            if (ans != "yes") return done(Status.CANCELLED, "Cancelled", tier = tier, understood = understood, extra = arrayOf("reason" to "user"))
        }

        // Dispatch (6.12): stop at the first failure or ambiguous relative step.
        runningSeq = run
        val steps = mutableListOf<StepOutcome>()
        val results = mutableListOf<StepResult>()
        val beforeVolume = state.get("volume") as Int?
        val beforeMute = state.get("mute") as Boolean?
        for ((idx, c) in calls.withIndex()) {
            val i = idx + 1
            val res = try {
                ctx.check()
                state.running = text; state.changed()
                r.execute(c, ctx)
            } catch (cx: Cancelled) {
                steps += StepOutcome(i, c.name, c.args, Status.CANCELLED, null, cx.reason)
                return done(Status.CANCELLED, "Stopped at step $i" + (if (cx.reason == "preempted") " (another button was pressed)" else ""),
                    steps, tier, understood, extra = arrayOf("reason" to cx.reason, "warning" to (if (i > 1) "The TV may be mid-menu" else null)))
            }
            results += res
            steps += StepOutcome(i, c.name, c.args, res.status, res.channel, res.detail)
            if (res.status in setOf(Status.FAILED, Status.UNSUPPORTED, Status.NEEDS_CONFIRMATION, Status.CANCELLED)) break
            if (i < calls.size && ("not resent" in res.detail || res.data["ambiguous"].bool == true)) break
        }
        var final = results.maxByOrNull { rank(it.status) }?.status ?: Status.FAILED
        if (results.size < calls.size && (final == Status.VERIFIED || final == Status.SENT_UNVERIFIED)) final = Status.SENT_UNVERIFIED
        val last = results.last()
        var msg = last.detail.ifEmpty { understood }
        if (calls.size > 1) msg = "$understood: " + if (final == Status.VERIFIED) "done" else last.detail.ifEmpty { final.wire }
        val undo = inverse(calls, results, beforeVolume, beforeMute)
        if (final == Status.VERIFIED || final == Status.SENT_UNVERIFIED) {
            context = RecentContext(monoMs(), calls, understood, undo)
            if (tier == "tier1") runCatching { planner?.remember(text, calls) }
        }
        val toggled = results.any { it.data["toggled"].bool == true }
        return done(final, msg, steps, tier, understood, undo != null,
            extra = arrayOf("toggled" to (if (toggled) true else null), "reason" to (if (final == Status.CANCELLED) last.data["reason"].str ?: "user" else null)))
    }

    private fun recentContext(): RecentContext? = context?.takeIf { monoMs() - it.ts <= CONTEXT_MS }

    private fun inverse(calls: List<ToolCall>, results: List<StepResult>, vol: Int?, mute: Boolean?): Pair<List<ToolCall>, String>? {
        if (calls.size != 1 || results.isEmpty() || results[0].status !in setOf(Status.VERIFIED, Status.SENT_UNVERIFIED)) return null
        val c = calls[0]
        return when (c.name) {
            "adjust_volume" -> {
                val d = -(c.args["delta"].int ?: return null)
                listOf(ToolCall("adjust_volume", jsonOf("delta" to d))) to "Volume ${if (d > 0) "up" else "down"} ${kotlin.math.abs(d)}"
            }
            "set_volume" -> {
                val before = results[0].data["before"].int ?: vol ?: return null
                listOf(ToolCall("set_volume", jsonOf("level" to before))) to "Set volume back to $before"
            }
            "mute" -> {
                val on = c.args["on"].bool
                if (on != null) listOf(ToolCall("mute", jsonOf("on" to !on))) to (if (on) "Unmute" else "Mute")
                else listOf(ToolCall("mute", jsonOf("on" to "toggle"))) to "Toggle mute back"
            }
            else -> null
        }
    }

    fun summ(c: ToolCall): String {
        val a = c.args
        return when (c.name) {
            "power" -> "Turn the TV ${a["state"].str}"
            "set_volume" -> "Set volume to ${a["level"].int}"
            "adjust_volume" -> { val d = a["delta"].int ?: 0; "Volume ${if (d > 0) "up" else "down"} ${kotlin.math.abs(d)}" }
            "mute" -> when (a["on"].bool) { true -> "Mute"; false -> "Unmute"; null -> "Toggle mute" }
            "launch_app" -> "Open ${catalog.name(a["app"].str ?: "")}"
            "search_app" -> "Search ${catalog.name(a["app"].str ?: "")} for \"${a["query"].str}\""
            "switch_input" -> "Switch to ${a["source"].str}"
            "type_text" -> "Type \"${a["text"].str}\""
            "press_keys" -> {
                val rep = a["repeat"].int ?: 1
                "Press " + ((a["keys"] as? JsonArray)?.joinToString(", ") { (it as JsonPrimitive).content } ?: "") + (if (rep != 1) " ×$rep" else "")
            }
            "media_control" -> (a["action"].str ?: "").replace("_", " ").replaceFirstChar { it.uppercase() }
            "set_channel" -> "Channel ${a["number"].int ?: a["direction"].str}"
            "get_state" -> "Report the TV's state"
            else -> c.name.replace("_", " ").replaceFirstChar { it.uppercase() }
        }
    }

    companion object {
        const val CONTEXT_MS = 120_000L
        const val PROMPT_MS = 30_000L
        const val PLAN_TIMEOUT_MS = 8_000L
        const val HOLD_CREDIT_EXPIRE_MS = 300L
        const val HOLD_STALL_MS = 1_000L
        const val HOLD_MAX_MS = 5_000L
        const val HOLD_MAX_VOLUP = 15

        fun rank(s: Status): Int = when (s) {
            Status.VERIFIED -> 0; Status.SENT_UNVERIFIED -> 1; Status.NEEDS_CONFIRMATION -> 2
            Status.UNSUPPORTED -> 3; Status.CANCELLED -> 4; Status.FAILED -> 5
        }
    }
}
