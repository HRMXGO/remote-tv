package app.remotetv.shared.ai

import app.remotetv.shared.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Closed tool set published to models (plan 8.3); port of hub/remotetv/ai/schema.py. */
object ToolSchema {
    val NAV_KEYS = listOf("KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT")
    val SELECT_KEYS = listOf("KEY_ENTER")
    val SAFE_KEYS = listOf(
        "KEY_RETURN", "KEY_HOME", "KEY_EXIT", "KEY_INFO", "KEY_GUIDE", "KEY_MENU",
        "KEY_VOLUP", "KEY_VOLDOWN", "KEY_MUTE", "KEY_CHUP", "KEY_CHDOWN",
        "KEY_PLAY", "KEY_PAUSE", "KEY_STOP", "KEY_REWIND", "KEY_FF",
        "KEY_SOURCE", "KEY_TOOLS",
    )
    val DIGIT_KEYS = (0..9).map { "KEY_$it" }
    val ALLOWED_KEYS = NAV_KEYS + SELECT_KEYS + SAFE_KEYS + DIGIT_KEYS
    val MEDIA_ACTIONS = listOf("play", "pause", "play_pause", "stop", "rewind", "fast_forward")

    data class Tool(val name: String, val description: String, val schema: JsonObject, val risk: String) {
        val properties: JsonObject get() = schema["properties"] as JsonObject
    }

    private fun s(v: String) = JsonPrimitive(v)
    private fun arr(vararg e: JsonElement) = JsonArray(e.toList())
    private fun o(vararg p: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*p))
    private val STR = o("type" to s("string"))
    private val NSTR = o("type" to arr(s("string"), s("null")))
    private fun obj(vararg props: Pair<String, JsonElement>) = o(
        "type" to s("object"),
        "properties" to o(*props),
        "required" to JsonArray(props.map { s(it.first) }),
        "additionalProperties" to JsonPrimitive(false),
    )
    private fun enumOf(vararg v: String) = o("type" to s("string"), "enum" to JsonArray(v.map { s(it) }))
    private fun intRange(min: Int, max: Int, nullable: Boolean = false) = o(
        "type" to (if (nullable) arr(s("integer"), s("null")) else s("integer")),
        "minimum" to JsonPrimitive(min), "maximum" to JsonPrimitive(max))

    val TOOLS: List<Tool> = listOf(
        Tool("power", "Turn the TV on or off.", obj("state" to enumOf("on", "off")), "low"),
        Tool("set_volume", "Set the TV volume to an absolute level 0-100.", obj("level" to intRange(0, 100)), "low"),
        Tool("adjust_volume", "Change the volume by a relative number of steps (positive = louder, negative = quieter).",
            obj("delta" to intRange(-50, 50)), "low"),
        Tool("mute", "Mute (true), unmute (false) or toggle mute.",
            obj("on" to o("anyOf" to arr(o("type" to s("boolean")), enumOf("toggle")))), "low"),
        Tool("switch_input", "Switch the TV input source. Use a name from the inputs list.", obj("source" to STR), "low"),
        Tool("launch_app", "Open an app. `app` must be an app from the catalog (name or id). `content` is reserved: always null.",
            obj("app" to STR, "content" to o("type" to s("null"))), "low"),
        Tool("list_apps", "List the installed apps.", obj(), "low"),
        Tool("search_app", "Open an app and search inside it for `query`.", obj("app" to STR, "query" to STR), "medium"),
        Tool("type_text", "Type text into the TV's focused text field; submit=true presses Enter afterwards.",
            obj("text" to STR, "submit" to o("type" to s("boolean"))), "medium"),
        Tool("press_keys", "Press remote keys, only when the user asked for specific keys. " +
            "`repeat` repeats the whole sequence (1-20, null = 1); `interval_ms` null = default.",
            obj(
                "keys" to o("type" to s("array"), "items" to enumOf(*ALLOWED_KEYS.toTypedArray())),
                "repeat" to intRange(1, 20, nullable = true),
                "interval_ms" to intRange(0, 2000, nullable = true),
            ), "medium"),
        Tool("navigate_menu", "Run a stored settings path by name (from the paths list only). `value` null if none.",
            obj("target" to STR, "value" to NSTR), "path"),
        Tool("media_control", "Playback control.", obj("action" to enumOf(*MEDIA_ACTIONS.toTypedArray())), "low"),
        Tool("set_channel", "Change channel: either a channel `number` or a `direction` (up/down); the other is null.",
            obj(
                "number" to intRange(1, 9999, nullable = true),
                "direction" to o("type" to arr(s("string"), s("null")), "enum" to arr(s("up"), s("down"), JsonNull)),
            ), "low"),
        Tool("run_macro", "Run a stored macro by name (from the macros list only).", obj("name" to STR), "path"),
        Tool("get_state", "Report the TV's current state (for questions about it).", obj(), "low"),
        Tool("ask_user", "Ask the user a short question when the request is ambiguous, unknown, unsafe or out of scope. " +
            "`options` may be empty.", obj("question" to STR, "options" to o("type" to s("array"), "items" to STR)), "low"),
    )
    val BY_NAME: Map<String, Tool> = TOOLS.associateBy { it.name }
    val TOOL_NAMES: List<String> = TOOLS.map { it.name }

    fun toolSpecs(): List<ToolSpec> = TOOLS.map { ToolSpec(it.name, it.description, stableJson(it.schema)) }

    /** Byte-stable `[{"description","name","parameters"}]` (sorted keys, compact). */
    fun toolsJson(): String = stableJson(JsonArray(TOOLS.map {
        o("name" to s(it.name), "description" to s(it.description), "parameters" to it.schema)
    }))

    /** Prompt suffix for models without native tool calling (JSON-text output). */
    fun jsonOutputInstructions(): String = """
Output format: reply with ONE JSON object and nothing else (no prose, no code fences):
{"calls":[{"name":"<tool name>","args":{<arguments>}}]}
- "calls" lists the tool calls in the order they must run (at most 8).
- Every tool's arguments are all required; pass null where a nullable argument is not used.
- Use only these tools (JSON schemas): ${toolsJson()}
Example: {"calls":[{"name":"set_volume","args":{"level":20}}]}
Example: {"calls":[{"name":"ask_user","args":{"question":"Which app do you mean?","options":[]}}]}
""".trim()

    /** Python `json.dumps(obj, sort_keys=True, separators=(",",":"), ensure_ascii=False)`. */
    fun stableJson(e: JsonElement): String = Json.encodeToString(JsonElement.serializer(), sortKeys(e))

    private fun sortKeys(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.entries.sortedBy { it.key }.associate { it.key to sortKeys(it.value) })
        is JsonArray -> JsonArray(e.map { sortKeys(it) })
        else -> e
    }
}
