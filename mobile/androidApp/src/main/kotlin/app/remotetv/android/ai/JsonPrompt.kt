package app.remotetv.android.ai

import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ToolSpec
import app.remotetv.shared.ai.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Builds the prompt for models without native tool calling (Gemini Nano, LiteRT-LM).
 *
 * On-device models have small windows (LiteRT-LM files are commonly built for 4096 tokens; ML Kit's
 * Prompt API input is about 4000), and the full JSON Schema tool list alone is ~2000 tokens. So the
 * 8.3 tools are rendered as compact signatures derived from the same schemas, e.g.
 * `set_volume(level: integer 0..100)`. The reply is still checked by the shared core against the
 * full schemas (6.10) and the risk policy (6.11); nothing here trusts the model.
 */
object JsonPrompt {
    fun system(req: ModelRequest): String = buildString {
        append(baseSystem(req.system))
        append("\n\nTools (all arguments required; use null where allowed):\n")
        append(toolSignatures(req.tools))
        append("\n\n")
        append(OUTPUT_FORMAT)
    }

    fun user(req: ModelRequest): String = buildString {
        append(req.user.trimEnd())
        req.repairError?.let {
            append("\n\nYour previous plan was rejected and nothing was executed. Error: ")
            append(it)
            append("\nReply with a corrected complete plan as JSON only.")
        }
    }

    /**
     * The shared planner appends `ToolSchema.jsonOutputInstructions()` (which inlines every JSON Schema)
     * to the system text. Strip it; the compact signatures below carry the same tool contract.
     */
    fun baseSystem(system: String): String {
        val full = ToolSchema.jsonOutputInstructions()
        val i = system.indexOf(full)
        return (if (i >= 0) system.removeRange(i, i + full.length) else system).trimEnd()
    }

    /** Single-string form for engines that take no separate system instruction. */
    fun combined(req: ModelRequest): String = system(req) + "\n\n" + user(req)

    fun toolSignatures(tools: List<ToolSpec>): String = tools.joinToString("\n") { t ->
        val schema = runCatching { Json.parseToJsonElement(t.parametersJson) as JsonObject }.getOrNull()
        val props = schema?.get("properties") as? JsonObject ?: JsonObject(emptyMap())
        val args = props.entries.joinToString(", ") { (k, v) -> "$k: ${typeOf(v)}" }
        "- ${t.name}($args): ${t.description}"
    }

    internal fun typeOf(e: JsonElement): String {
        val o = e as? JsonObject ?: return "any"
        (o["anyOf"] as? JsonArray)?.let { alts -> return alts.joinToString(" | ") { typeOf(it) } }
        val enumVals = (o["enum"] as? JsonArray)?.map { if (it is JsonNull) "null" else "\"${it.jsonPrimitive.content}\"" }
        val types = when (val t = o["type"]) {
            is JsonPrimitive -> listOfNotNull(t.contentOrNull)
            is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
        val nullable = "null" in types
        val base = types.firstOrNull { it != "null" }
        val core = when {
            enumVals != null -> enumVals.filter { it != "null" }.joinToString("|")
            base == "integer" || base == "number" -> {
                val min = o["minimum"]?.jsonPrimitive?.contentOrNull
                val max = o["maximum"]?.jsonPrimitive?.contentOrNull
                if (min != null && max != null) "$base $min..$max" else base
            }
            base == "array" -> "[${o["items"]?.let { typeOf(it) } ?: "any"}]"
            base != null -> base
            nullable -> return "null"
            else -> "any"
        }
        return if (nullable || enumVals?.contains("null") == true) "$core or null" else core
    }

    const val OUTPUT_FORMAT = """Output format: reply with ONE JSON object and nothing else (no prose, no code fences):
{"calls":[{"name":"<tool name>","args":{<arguments>}}]}
- "calls" lists the tool calls in the order they must run (at most 8).
- Use only the tools above, with exactly their argument names.
Example: {"calls":[{"name":"set_volume","args":{"level":20}}]}
Example: {"calls":[{"name":"ask_user","args":{"question":"Which app do you mean?","options":[]}}]}"""
}
