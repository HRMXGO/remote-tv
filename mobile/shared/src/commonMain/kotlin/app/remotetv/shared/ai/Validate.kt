package app.remotetv.shared.ai

import app.remotetv.shared.AppInfo
import app.remotetv.shared.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A stored path, recipe or macro. kind: set | toggle | open | macro. */
data class PathInfo(val name: String, val risk: String = "medium", val kind: String = "open")

data class PlanContext(
    val apps: List<AppInfo> = emptyList(),
    val inputs: List<String> = Entities.DEFAULT_INPUTS,
    val paths: Map<String, PathInfo> = emptyMap(),
    val macros: Map<String, PathInfo> = emptyMap(),
    val appAliases: Map<String, String> = emptyMap(),
)

class ValidationError(message: String) : IllegalArgumentException(message)

// ---- Python-semantics helpers over JSON values ------------------------------------------
internal object Py {
    fun isInt(v: JsonElement?): Boolean =
        v is JsonPrimitive && !v.isString && v !is JsonNull && v.content.toLongOrNull() != null
    fun asLong(v: JsonElement?): Long? = if (isInt(v)) (v as JsonPrimitive).content.toLong() else null
    fun isBool(v: JsonElement?): Boolean =
        v is JsonPrimitive && !v.isString && (v.content == "true" || v.content == "false")
    fun asBool(v: JsonElement?): Boolean? = if (isBool(v)) (v as JsonPrimitive).content == "true" else null
    fun isNumber(v: JsonElement?): Boolean =
        v is JsonPrimitive && !v.isString && v !is JsonNull && !isBool(v) && v.content.toDoubleOrNull() != null
    fun asDouble(v: JsonElement?): Double? = if (isNumber(v)) (v as JsonPrimitive).content.toDouble() else null
    fun isStr(v: JsonElement?): Boolean = v is JsonPrimitive && v.isString
    fun asStr(v: JsonElement?): String? = if (isStr(v)) (v as JsonPrimitive).content else null
    fun isNull(v: JsonElement?): Boolean = v == null || v is JsonNull

    /** Python `v in (True, False)` membership: True == 1 == 1.0, False == 0 == 0.0. */
    fun pyBoolEq(v: JsonElement?): Boolean? = when {
        isBool(v) -> asBool(v)
        isNumber(v) -> when (asDouble(v)) { 1.0 -> true; 0.0 -> false; else -> null }
        else -> null
    }

    /** Python truthiness. */
    fun truthy(v: JsonElement?): Boolean = when {
        isNull(v) -> false
        isBool(v) -> asBool(v)!!
        isNumber(v) -> asDouble(v) != 0.0
        isStr(v) -> asStr(v)!!.isNotEmpty()
        v is JsonArray -> v.isNotEmpty()
        v is JsonObject -> v.isNotEmpty()
        else -> true
    }

    /** Python `str(v)`. */
    fun str(v: JsonElement?): String = when {
        isNull(v) -> "None"
        isBool(v) -> if (asBool(v)!!) "True" else "False"
        isStr(v) -> asStr(v)!!
        else -> v.toString()
    }

    /** Python `repr(v)` (approximate for containers). */
    fun repr(v: JsonElement?): String = when {
        isStr(v) -> "'" + asStr(v)!!.replace("\\", "\\\\").replace("'", "\\'") + "'"
        v is JsonArray -> v.joinToString(", ", "[", "]") { repr(it) }
        else -> str(v)
    }

    fun reprList(v: List<String>): String = v.joinToString(", ", "[", "]") { repr(JsonPrimitive(it)) }
}

/** Validator: schema, entity existence and capability checks on a whole plan (6.1, 8.3); port of ai/validate.py. */
object Validator {
    const val MAX_PLAN_STEPS = 8
    const val MAX_TEXT = 200

    private fun nonEmptyStr(name: String, field: String, v: JsonElement?, maxLen: Int = MAX_TEXT): String {
        val s = Py.asStr(v)
        if (s == null || s.isBlank()) throw ValidationError("$name: `$field` must be a non-empty string")
        if (s.length > maxLen) throw ValidationError("$name: `$field` longer than $maxLen characters")
        return s.trim()
    }

    private fun nullable(spec: JsonElement): Boolean {
        val t = (spec as? JsonObject)?.get("type") ?: return false
        return (t is JsonPrimitive && t.content == "null") || (t is JsonArray && t.any { (it as? JsonPrimitive)?.content == "null" })
    }

    /** Return a normalized copy of `call` or throw [ValidationError]. */
    fun validateCall(call: ToolCall, ctx: PlanContext): ToolCall {
        val name = call.name
        val tool = ToolSchema.BY_NAME[name] ?: throw ValidationError("unknown tool `$name`; use only the provided tools")
        val args = LinkedHashMap<String, JsonElement>(call.args)
        val props = tool.properties
        for ((k, spec) in props) if (k !in args && nullable(spec)) args[k] = JsonNull
        val extra = (args.keys - props.keys).sorted()
        if (extra.isNotEmpty()) throw ValidationError("$name: unknown argument(s) ${Py.reprList(extra)}")
        val missing = (props.keys - args.keys).sorted()
        if (missing.isNotEmpty()) throw ValidationError("$name: missing argument(s) ${Py.reprList(missing)} (pass null if not used)")

        when (name) {
            "power" -> if (Py.asStr(args["state"]) !in setOf("on", "off")) throw ValidationError("power: `state` must be 'on' or 'off'")
            "set_volume" -> {
                val lv = Py.asLong(args["level"])
                if (lv == null || lv !in 0..100) throw ValidationError("set_volume: `level` must be an integer 0-100")
            }
            "adjust_volume" -> {
                val d = Py.asLong(args["delta"])
                if (d == null || d == 0L || d !in -50..50) throw ValidationError("adjust_volume: `delta` must be a non-zero integer -50..50")
            }
            "mute" -> {
                val v = args["on"]
                if (Py.pyBoolEq(v) == null && Py.asStr(v) != "toggle") throw ValidationError("mute: `on` must be true, false or 'toggle'")
            }
            "switch_input" -> {
                val src = Entities.resolveInput(Py.str(args["source"]), ctx.inputs)
                    ?: throw ValidationError("switch_input: unknown source ${Py.repr(args["source"])}; inputs are ${Py.reprList(ctx.inputs)}")
                args["source"] = JsonPrimitive(src)
            }
            "launch_app", "search_app" -> {
                val app = Entities.resolveApp(Py.str(args["app"]), ctx.apps, ctx.appAliases)
                    ?: throw ValidationError("$name: app ${Py.repr(args["app"])} is not in the catalog; use ask_user to ask which app")
                args["app"] = JsonPrimitive(app.appId)
                if (name == "launch_app") args["content"] = JsonNull
                else args["query"] = JsonPrimitive(nonEmptyStr(name, "query", args["query"], 100))
            }
            "list_apps", "get_state" -> {}
            "type_text" -> {
                val text = Py.asStr(args["text"])
                if (text.isNullOrEmpty()) throw ValidationError("type_text: `text` must be a non-empty string")
                if (text.length > MAX_TEXT) throw ValidationError("type_text: `text` longer than $MAX_TEXT")
                if (!Py.isBool(args["submit"])) throw ValidationError("type_text: `submit` must be boolean")
            }
            "press_keys" -> {
                val keys = args["keys"] as? JsonArray
                if (keys == null || keys.isEmpty() || keys.size > 20) throw ValidationError("press_keys: `keys` must be a list of 1-20 keys")
                for (k in keys) if (Py.asStr(k) !in ToolSchema.ALLOWED_KEYS) throw ValidationError("press_keys: key ${Py.repr(k)} not allowed")
                val rep = args["repeat"]
                if (Py.isNull(rep)) args["repeat"] = JsonPrimitive(1)
                else {
                    val r = Py.asLong(rep)
                    if (r == null || r !in 1..20) throw ValidationError("press_keys: `repeat` must be 1-20 or null")
                }
                val iv = args["interval_ms"]
                if (!Py.isNull(iv)) {
                    val i = Py.asLong(iv)
                    if (i == null || i !in 0..2000) throw ValidationError("press_keys: `interval_ms` must be 0-2000 or null")
                }
                if (keys.size * Py.asLong(args["repeat"])!! > 40) throw ValidationError("press_keys: more than 40 presses in total")
            }
            "navigate_menu" -> {
                val tgt = args["target"]
                if (Py.asStr(tgt) == null || Py.asStr(tgt) !in ctx.paths)
                    throw ValidationError("navigate_menu: no stored path named ${Py.repr(tgt)}; use ask_user (the user can teach one)")
                if (!Py.isNull(args["value"]) && !Py.isStr(args["value"])) throw ValidationError("navigate_menu: `value` must be a string or null")
            }
            "media_control" -> if (Py.asStr(args["action"]) !in ToolSchema.MEDIA_ACTIONS)
                throw ValidationError("media_control: `action` must be one of ${Py.reprList(ToolSchema.MEDIA_ACTIONS)}")
            "set_channel" -> {
                val num = args["number"]; val dirn = args["direction"]
                if (Py.isNull(num) == Py.isNull(dirn)) throw ValidationError("set_channel: give exactly one of `number` or `direction`")
                if (!Py.isNull(num)) {
                    val n = Py.asLong(num)
                    if (n == null || n !in 1..9999) throw ValidationError("set_channel: `number` must be 1-9999")
                }
                if (!Py.isNull(dirn) && Py.asStr(dirn) !in setOf("up", "down")) throw ValidationError("set_channel: `direction` must be 'up' or 'down'")
            }
            "run_macro" -> {
                val n = args["name"]
                if (Py.asStr(n) == null || Py.asStr(n) !in ctx.macros) throw ValidationError("run_macro: no stored macro named ${Py.repr(n)}")
            }
            "ask_user" -> {
                args["question"] = JsonPrimitive(nonEmptyStr(name, "question", args["question"], 300))
                val opts = args["options"] as? JsonArray
                if (opts == null || opts.size > 6 || !opts.all { Py.asStr(it)?.isNotEmpty() == true })
                    throw ValidationError("ask_user: `options` must be a list of up to 6 strings")
            }
        }
        return ToolCall(name, JsonObject(args))
    }

    fun validatePlan(calls: List<ToolCall>, ctx: PlanContext): List<ToolCall> {
        if (calls.isEmpty()) throw ValidationError("no tool call returned; every answer must be a tool call (ask_user for questions)")
        if (calls.size > MAX_PLAN_STEPS) throw ValidationError("plan has ${calls.size} steps; the maximum is $MAX_PLAN_STEPS")
        val out = calls.map { validateCall(it, ctx) }
        if (out.any { it.name == "ask_user" } && out.size > 1) throw ValidationError("ask_user must be the only call in a plan")
        return out
    }
}
