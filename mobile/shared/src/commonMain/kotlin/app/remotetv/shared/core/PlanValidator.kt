package app.remotetv.shared.core

import app.remotetv.shared.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** Brain-side validator (plan 6.1, 6.3, 6.7, 6.11): checks a WHOLE plan before any step runs.
 *  Port of hub/remotetv/core/validator.py. */
data class Verdict(
    var ok: Boolean,
    val errors: MutableList<String> = mutableListOf(),
    val confirm: MutableList<String> = mutableListOf(),
    val calls: MutableList<ToolCall> = mutableListOf(),
)

object PlanValidator {
    const val MAX_STEPS = 10
    val STORE_APPS = setOf("samsung apps", "apps", "store", "galaxy store", "smart hub")
    private val OK_WORDS = Regex("\\b(ok|okay|enter|select|confirm|press ok|click)\\b")

    private fun userAskedForOk(text: String) = OK_WORDS.containsMatchIn(text.lowercase())

    /** Python-style number: int/float, not bool, not string. */
    private fun num(e: JsonElement?): Double? {
        val p = e as? JsonPrimitive ?: return null
        if (p.isString || p is JsonNull || p.booleanOrNull != null) return null
        return p.doubleOrNull
    }

    private fun isInt(e: JsonElement?): Boolean {
        val d = num(e) ?: return false
        return (e as JsonPrimitive).content.none { it == '.' || it == 'e' || it == 'E' } && d == kotlin.math.floor(d)
    }

    private fun strOf(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun fmt(d: Double): String = d.toLong().toString()

    const val MAX_CONTENT = 512

    /** launch_app.content (deep-link launch data, sent as the WebSocket metaTag) is opt-in: only a direct
     *  call from the phone may set it. Tier 1 and the AI never do; theirs is dropped. Hub: content_errors. */
    private fun contentErrors(i: Int, a: MutableMap<String, JsonElement>, origin: String): String? {
        val c = a["content"]
        if (c == null || c is JsonNull) return null
        if (origin == "tier1" || origin == "tier2") { a["content"] = JsonNull; return null }
        val s = strOf(c)
        if (s.isNullOrEmpty() || s.length > MAX_CONTENT || s.any { it.code < 32 })
            return "step $i: launch_app.content must be a non-empty line of at most $MAX_CONTENT characters"
        return null
    }

    fun validate(calls: List<ToolCall>, origin: String, text: String, catalog: Catalog, currentVolume: Int?,
                 power: String?): Verdict {
        val v = Verdict(ok = true)
        if (calls.isEmpty()) return Verdict(false, mutableListOf("empty plan"))
        if (calls.size > MAX_STEPS) return Verdict(false, mutableListOf("plan has ${calls.size} steps (max $MAX_STEPS)"))
        var vol = currentVolume
        for ((idx, c) in calls.withIndex()) {
            val i = idx + 1
            if (c.name !in TOOLS) { v.errors += "step $i: unknown tool '${c.name}'"; continue }
            val a = c.args.toMutableMap()
            val n = c.name
            when (n) {
                "power" -> if (strOf(a["state"]) !in setOf("on", "off")) v.errors += "step $i: power.state must be on/off"
                "set_volume" -> {
                    val lvl = num(a["level"])
                    if (lvl == null || lvl < 0 || lvl > 100) v.errors += "step $i: set_volume.level must be 0-100"
                    else {
                        val l = lvl.toInt()
                        a["level"] = JsonPrimitive(l)
                        if ((origin == "tier1" || origin == "tier2") && (lvl > 60 || (vol != null && lvl - vol > 30)))
                            v.confirm += "Set volume to $l" + (if (vol != null) " (now $vol)" else "") + "?"
                        vol = l
                    }
                }
                "adjust_volume" -> {
                    val d = num(a["delta"])
                    if (d == null || d == 0.0 || kotlin.math.abs(d) > 50) v.errors += "step $i: adjust_volume.delta must be a nonzero integer within ±50"
                    else {
                        val di = d.toInt()
                        a["delta"] = JsonPrimitive(di)
                        if ((origin == "tier1" || origin == "tier2") && (d > 30 || (vol != null && vol + d > 60 && d > 0)))
                            v.confirm += "Raise volume by $di" + (if (vol != null) " (now $vol)" else "") + "?"
                        if (vol != null) vol = (vol + di).coerceIn(0, 100)
                    }
                }
                "mute" -> {
                    val on = a["on"] as? JsonPrimitive
                    val okv = on != null && (on.booleanOrNull != null && !on.isString || (on.isString && on.content == "toggle"))
                    if (!okv) v.errors += "step $i: mute.on must be true/false/toggle"
                }
                "switch_input" -> if (strOf(a["source"])?.isNotBlank() != true) v.errors += "step $i: switch_input.source required"
                "launch_app", "search_app" -> {
                    val app = strOf(a["app"])
                    val appId = app?.let { catalog.resolve(it) }
                    if (appId == null) v.errors += "step $i: unknown app '${app ?: a["app"]}'"
                    else {
                        a["app"] = JsonPrimitive(appId)
                        if (origin == "tier2" && catalog.name(appId).lowercase() in STORE_APPS)
                            v.confirm += "Open ${catalog.name(appId)} (a store)?"
                    }
                    if (n == "search_app" && strOf(a["query"]) == null) v.errors += "step $i: search_app.query required"
                    if (n == "launch_app") contentErrors(i, a, origin)?.let { v.errors += it }
                }
                "type_text" -> {
                    if (strOf(a["text"]).isNullOrEmpty()) v.errors += "step $i: type_text.text required"
                    a["submit"] = JsonPrimitive(truthy(a["submit"]))
                }
                "press_keys" -> {
                    val keys = a["keys"] as? JsonArray
                    if (keys == null || keys.isEmpty() || keys.size > 20) { v.errors += "step $i: press_keys.keys must be 1-20 keys"; continue }
                    val norm = keys.map { strOf(it)?.let { k -> Keys.normalize(k) } }
                    if (norm.any { it == null }) { v.errors += "step $i: unknown key in $keys"; continue }
                    if ("power" in norm) v.errors += "step $i: use the power tool, not the power key"
                    val repEl = a["repeat"]
                    val rep: Int? = if (repEl == null || repEl is JsonNull || num(repEl) == 0.0) 1
                        else if (isInt(repEl)) num(repEl)!!.toInt() else null
                    if (rep == null || rep !in 1..20) v.errors += "step $i: repeat must be 1-20"
                    a["keys"] = JsonArray(norm.map { JsonPrimitive(it) })
                    a["repeat"] = if (rep != null) JsonPrimitive(rep) else (repEl ?: JsonNull)
                    if (origin == "tier2") {
                        val r = rep ?: 1
                        if ("ok" in norm && !userAskedForOk(text))
                            v.confirm += "The plan presses OK, which may confirm something on screen. Go ahead?"
                        else if (power == null && norm.size * r > 1)
                            v.confirm += "I can't see the TV's state. Send these keys anyway?"
                    }
                }
                "media_control" -> if (strOf(a["action"]) !in setOf("play", "pause", "play_pause", "toggle", "stop", "rewind", "fast_forward", "ff"))
                    v.errors += "step $i: unknown media action '${strOf(a["action"])}'"
                "set_channel" -> {
                    val numEl = a["number"].takeUnless { it is JsonNull }
                    val dEl = a["direction"].takeUnless { it is JsonNull }
                    if ((numEl == null) == (dEl == null)) v.errors += "step $i: set_channel needs exactly one of number/direction"
                    else if (numEl != null && (!isInt(numEl) || num(numEl)!! !in 0.0..9999.0)) v.errors += "step $i: bad channel number"
                    else if (dEl != null && strOf(dEl) !in setOf("up", "down")) v.errors += "step $i: direction must be up/down"
                }
                "ask_user" -> {
                    if (strOf(a["question"]) == null) v.errors += "step $i: ask_user.question required"
                    if (calls.size > 1) v.errors += "ask_user must be the only step"
                }
            }
            v.calls += ToolCall(n, JsonObject(a))
        }
        v.ok = v.errors.isEmpty()
        return v
    }

    private fun truthy(e: JsonElement?): Boolean {
        val p = e as? JsonPrimitive ?: return e is JsonArray && e.isNotEmpty() || e is JsonObject && e.isNotEmpty()
        if (p is JsonNull) return false
        if (p.isString) return p.content.isNotEmpty()
        p.booleanOrNull?.let { return it }
        return (p.doubleOrNull ?: 0.0) != 0.0
    }
}
