package app.remotetv.shared.ai

import app.remotetv.shared.AppInfo
import app.remotetv.shared.LocalModel
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.Status
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import app.remotetv.shared.monoMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.random.Random

const val FAIL_MESSAGE = "I couldn't turn that into a safe action"
/** Every model failed before replying (unavailable, refused, timed out): say so, not "unsafe". */
const val UNREACHABLE_MESSAGE = "The AI isn't answering right now, so only simple commands work " +
    "(like \"open netflix\" or \"volume 20\")"

fun noModelReplied(attempts: List<Map<String, Any?>>): Boolean =
    attempts.isNotEmpty() && attempts.all { "kind" in it || "skipped" in it || it["error"] == "deadline" }

class PlanningError(message: String = FAIL_MESSAGE, val status: Status = Status.FAILED,
                    val attempts: List<Map<String, Any?>> = emptyList()) : RuntimeException(message)

data class PlanResult(
    val calls: List<ToolCall>,
    /** null = ready to run; NEEDS_CONFIRMATION; UNSUPPORTED (refused); FAILED; CANCELLED. */
    val status: Status? = null,
    val message: String = "",
    val provider: String? = null,
    val risk: RiskVerdict = RiskVerdict(),
    var attempts: List<Map<String, Any?>> = emptyList(),
    var elapsedMs: Long = 0,
    val confirmationId: String? = null,
)

/** Human description of a call (confirmation questions). */
fun describe(call: ToolCall): String {
    val a = call.args
    return when (call.name) {
        "power" -> "turn the TV ${Py.str(a["state"])}"
        "set_volume" -> "set volume to ${Py.str(a["level"])}"
        "adjust_volume" -> Py.asLong(a["delta"])?.let { "change volume by ${if (it >= 0) "+" else ""}$it" } ?: "change volume"
        "launch_app" -> "open ${Py.str(a["app"])}"
        "search_app" -> "search ${Py.str(a["app"])} for \"${Py.str(a["query"])}\""
        "type_text" -> "type \"${Py.str(a["text"])}\"" + if (Py.truthy(a["submit"])) " and submit" else ""
        "press_keys" -> {
            val keys = (a["keys"] as? JsonArray)?.joinToString(", ") { Py.str(it).replace("KEY_", "") } ?: ""
            val rep = Py.asLong(a["repeat"]) ?: 1
            "press $keys" + if (rep > 1) " ×$rep" else ""
        }
        "navigate_menu" -> "run \"${Py.str(a["target"])}\"" + if (Py.truthy(a["value"])) " = ${Py.str(a["value"])}" else ""
        "run_macro" -> "run macro \"${Py.str(a["name"])}\""
        else -> call.name.replace("_", " ")
    }
}

/**
 * Tier 2 planner over on-device models (port of hub/remotetv/ai/planner.py `LLMPlanner`).
 * Models are tried in chain order; each gets one repair turn; every plan is validated and risk-checked.
 */
class LocalPlanner(
    var models: List<LocalModel>,
    var deadlineMs: Long = 8000,
    var modelTimeoutMs: Long? = null,
    inputs: List<String>? = null,
    paths: List<PathInfo> = emptyList(),
    macros: List<PathInfo> = emptyList(),
    var appAliases: Map<String, String> = emptyMap(),
    var contextTtlMs: Long = 120_000,
    var confirmTtlMs: Long = 60_000,
    /** Appended to the system prompt for models that answer with JSON text. */
    var jsonInstructions: Boolean = true,
    /** AI on demand (AiWake.kt): the home GPU machine's AI manager, or null (model always on). */
    var waker: AiWaker? = null,
) {
    var inputs: List<String> = inputs ?: Entities.DEFAULT_INPUTS
    var paths: Map<String, PathInfo> = paths.associateBy { it.name }
    var macros: Map<String, PathInfo> = macros.associateBy { it.name }
    private val history = mutableListOf<Triple<Long, String, List<ToolCall>>>()
    private val pending = LinkedHashMap<String, Pair<Long, List<ToolCall>>>()

    companion object {
        val CONFIRM_WORDS = setOf("confirm", "yes", "yes confirm", "go ahead", "do it")
        val CANCEL_WORDS = setOf("cancel", "no", "stop", "never mind", "nevermind")
        private val jsonLenient = Json { isLenient = true; ignoreUnknownKeys = true }
    }

    // -- context ---------------------------------------------------------------
    fun history(): List<Pair<String, List<ToolCall>>> {
        val now = monoMs()
        val keep = history.filter { now - it.first <= contextTtlMs }.takeLast(2)
        history.clear(); history.addAll(keep)
        return keep.map { it.second to it.third }
    }

    /** Record a completed turn (the coordinator also calls this for Tier 1 turns). */
    fun remember(text: String, calls: List<ToolCall>) {
        history.add(Triple(monoMs(), text, calls.toList()))
        while (history.size > 2) history.removeAt(0)
    }

    fun clearContext() = history.clear()

    // -- confirmation ------------------------------------------------------------
    fun confirm(confirmationId: String): List<ToolCall>? {
        val item = pending.remove(confirmationId) ?: return null
        if (monoMs() - item.first > confirmTtlMs) return null
        return item.second
    }

    fun cancel(confirmationId: String) { pending.remove(confirmationId) }

    fun context(apps: List<AppInfo>) = PlanContext(apps = apps, inputs = inputs, paths = paths, macros = macros, appAliases = appAliases)

    /** Throws [PlanningError] on failure/cancel; otherwise returns the calls (maybe one ask_user). */
    suspend fun plan(text: String, state: TVState, apps: List<AppInfo>): List<ToolCall> {
        val r = planDetailed(text, state, apps)
        if (r.status == Status.FAILED || r.status == Status.CANCELLED) throw PlanningError(r.message, r.status, r.attempts)
        return r.calls
    }

    private fun answerPending(text: String): PlanResult? {
        val word = text.trim().trim('.', '!').lowercase()
        if (word !in CONFIRM_WORDS && word !in CANCEL_WORDS) return null
        val now = monoMs()
        val live = pending.entries.filter { now - it.value.first <= confirmTtlMs }
        if (live.isEmpty()) return null
        val cid = live.maxWith(compareBy<Map.Entry<String, Pair<Long, List<ToolCall>>>> { it.value.first }.thenBy { it.key }).key
        if (word in CANCEL_WORDS) {
            cancel(cid)
            return PlanResult(emptyList(), Status.CANCELLED, "Cancelled. Nothing was changed.", "confirmation")
        }
        val calls = confirm(cid) ?: emptyList()
        remember(text, calls)
        return PlanResult(calls, null, "", "confirmation", confirmationId = cid)
    }

    suspend fun planDetailed(text: String, state: TVState, apps: List<AppInfo>): PlanResult {
        val t0 = monoMs()
        answerPending(text)?.let { return it }
        val deadline = t0 + deadlineMs
        val ctx = context(apps)
        val userMsg = Prompt.buildUserMessage(text, state, ctx, history())
        val attempts = mutableListOf<Map<String, Any?>>()
        if (models.isEmpty()) return PlanResult(emptyList(), Status.FAILED, "No AI provider is configured for this mode", attempts = attempts)
        for (m in models) {
            if (deadline - monoMs() <= 50) { attempts.add(mapOf("provider" to m.name, "skipped" to "deadline")); break }
            val available = try { m.isAvailable() } catch (e: CancellationException) { throw e } catch (e: Throwable) { false }
            if (!available) { attempts.add(mapOf("provider" to m.name, "skipped" to "unavailable")); continue }
            val result = tryModel(m, userMsg, text, state, ctx, deadline, attempts)
            if (result != null) {
                result.attempts = attempts
                result.elapsedMs = monoMs() - t0
                return result
            }
        }
        val msg = if (noModelReplied(attempts)) noReplyMessage(deadline) else FAIL_MESSAGE
        return PlanResult(emptyList(), Status.FAILED, msg, attempts = attempts, elapsedMs = monoMs() - t0)
    }

    /** No model answered. With an AI manager ([waker]), ask it to start the model (one call, bounded
     *  by the waker's timeout and what is left of the planning budget) and say what it is doing. */
    private suspend fun noReplyMessage(deadline: Long): String {
        val w = waker ?: return UNREACHABLE_MESSAGE
        val left = deadline - monoMs()
        if (left < 100) return UNREACHABLE_MESSAGE
        return AiWake.message(w.wake(minOf(w.timeoutMs, left)))
    }

    private suspend fun tryModel(m: LocalModel, userMsg: String, text: String, state: TVState, ctx: PlanContext,
                                 deadline: Long, attempts: MutableList<Map<String, Any?>>): PlanResult? {
        var repairError: String? = null
        val system = if (jsonInstructions) Prompt.SYSTEM_PROMPT + "\n" + ToolSchema.jsonOutputInstructions() else Prompt.SYSTEM_PROMPT
        for (turn in 0 until 2) {
            val remaining = deadline - monoMs()
            if (remaining <= 50) { attempts.add(mapOf("provider" to m.name, "turn" to turn, "error" to "deadline")); return null }
            val timeout = minOf(remaining, modelTimeoutMs ?: remaining)
            val start = monoMs()
            val reply: ModelReply = try {
                withTimeout(timeout) {
                    m.complete(ModelRequest(system, userMsg, ToolSchema.toolSpecs(), ToolSchema.toolsJson(), repairError, timeout))
                }
            } catch (e: TimeoutCancellationException) {
                attempts.add(mapOf("provider" to m.name, "turn" to turn, "error" to "timed out", "kind" to "timeout")); return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                attempts.add(mapOf("provider" to m.name, "turn" to turn, "error" to (e.message ?: e.toString()), "kind" to "error")); return null
            }
            val rec = mutableMapOf<String, Any?>("provider" to m.name, "turn" to turn, "ms" to (monoMs() - start))
            attempts.add(rec)
            try {
                val raw = convert(reply)
                rec["calls"] = raw.map { it.name }
                val calls = Validator.validatePlan(raw, ctx)
                val verdict = Risk.assess(calls, text, state, ctx)
                if (verdict.action == "reject") throw ValidationError(verdict.reasons.joinToString("; "))
                return finish(m.name, text, calls, verdict)
            } catch (e: ValidationError) {
                rec["invalid"] = e.message
                if (repairError != null) return null
                repairError = "Plan rejected, nothing was executed. Error: ${e.message}. " +
                    "Reply with a corrected complete plan as tool calls, or ask_user."
            }
        }
        return null
    }

    private fun finish(model: String, text: String, calls: List<ToolCall>, verdict: RiskVerdict): PlanResult {
        if (verdict.action == "refuse") {
            val msg = verdict.reasons.last()
            val q = ToolCall("ask_user", buildJsonObject {
                put("question", JsonPrimitive(msg.replaceFirstChar { it.uppercase() } + "."))
                put("options", JsonArray(emptyList()))
            })
            return PlanResult(listOf(q), Status.UNSUPPORTED, msg, model, verdict)
        }
        if (verdict.action == "confirm") {
            val cid = (1..12).map { "0123456789abcdef"[Random.nextInt(16)] }.joinToString("")
            val now = monoMs()
            pending.entries.removeAll { now - it.value.first > confirmTtlMs }
            pending[cid] = now to calls
            val summary = calls.joinToString("; then ") { describe(it) }
            val question = "Confirm: $summary? (${verdict.reasons.distinct().joinToString("; ")})"
            val q = ToolCall("ask_user", buildJsonObject {
                put("question", JsonPrimitive(question))
                put("options", JsonArray(listOf(JsonPrimitive("Confirm"), JsonPrimitive("Cancel"))))
                put("confirmation", buildJsonObject {
                    put("id", JsonPrimitive(cid))
                    put("reasons", JsonArray(verdict.reasons.map { JsonPrimitive(it) }))
                    put("calls", JsonArray(calls.map { c -> buildJsonObject { put("name", JsonPrimitive(c.name)); put("args", c.args) } }))
                })
            })
            return PlanResult(listOf(q), Status.NEEDS_CONFIRMATION, question, model, verdict, confirmationId = cid)
        }
        if (!(calls.size == 1 && calls[0].name == "ask_user")) remember(text, calls)
        return PlanResult(calls, null, "", model, verdict)
    }

    /** Model reply -> raw ToolCalls (native calls, or JSON text). Throws ValidationError. */
    fun convert(reply: ModelReply): List<ToolCall> {
        if (reply.calls.isNotEmpty()) {
            return reply.calls.map { c ->
                val args = try { jsonLenient.parseToJsonElement(c.argsJson.ifBlank { "{}" }) } catch (e: Exception) { null }
                if (args !is JsonObject) throw ValidationError("${c.name}: arguments could not be parsed")
                ToolCall(c.name, args)
            }
        }
        return parseJsonText(reply.text)
    }

    /** Extract `{"calls":[...]}`, a bare array, or a single `{"name","args"}` object from model text. */
    fun parseJsonText(text: String): List<ToolCall> {
        val noText = "you replied with text; every answer must be tool calls (use ask_user for questions or explanations)"
        var t = text.trim()
        if (t.isEmpty()) throw ValidationError(noText)
        // strip code fences
        Regex("```(?:json|JSON)?\\s*([\\s\\S]*?)```").find(t)?.let { t = it.groupValues[1].trim() }
        val start = t.indexOfFirst { it == '{' || it == '[' }
        if (start < 0) throw ValidationError(noText)
        val close = if (t[start] == '{') '}' else ']'
        val end = t.lastIndexOf(close)
        if (end <= start) throw ValidationError("the JSON reply could not be parsed")
        val el = try { jsonLenient.parseToJsonElement(t.substring(start, end + 1)) } catch (e: Exception) {
            throw ValidationError("the JSON reply could not be parsed: ${e.message?.take(80)}")
        }
        val list: List<JsonElement> = when {
            el is JsonArray -> el
            el is JsonObject && el["calls"] is JsonArray -> el["calls"] as JsonArray
            el is JsonObject && el["name"] != null -> listOf(el)
            else -> throw ValidationError("expected {\"calls\":[{\"name\":...,\"args\":{...}}]}")
        }
        return list.map { item ->
            val o = item as? JsonObject ?: throw ValidationError("each call must be an object with name and args")
            val name = Py.asStr(o["name"] ?: o["tool"]) ?: throw ValidationError("a call has no tool name")
            val args = o["args"] ?: o["arguments"] ?: o["parameters"] ?: JsonObject(emptyMap())
            val argsObj = when (args) {
                is JsonObject -> args
                is JsonPrimitive -> if (args.isString) (try { jsonLenient.parseToJsonElement(args.content) } catch (e: Exception) { null }) as? JsonObject
                    ?: throw ValidationError("$name: arguments could not be parsed") else throw ValidationError("$name: arguments could not be parsed")
                else -> throw ValidationError("$name: arguments could not be parsed")
            }
            ToolCall(name, argsObj)
        }
    }
}
