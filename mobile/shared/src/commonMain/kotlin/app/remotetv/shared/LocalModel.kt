package app.remotetv.shared

/**
 * On-device language model, implemented per platform (Gemini Nano, LiteRT, Apple Foundation Models).
 * See docs/impl2/SHARED_API.md §6. Every reply is validated and risk-checked by the core.
 */
interface LocalModel {
    /** "gemini-nano", "litert-gemma", "apple-fm", ... */
    val name: String
    /** Cheap check; false -> skipped in the chain. */
    suspend fun isAvailable(): Boolean
    /** Throw [ModelUnavailable] (or any exception) to fall through to the next model. */
    suspend fun complete(request: ModelRequest): ModelReply
}

data class ModelRequest(
    /** System prompt (same text as hub/remotetv/ai/prompt.py). */
    val system: String,
    /** User message incl. state, apps, inputs and recent context, as `<tv_data>` + `<request>` blocks. */
    val user: String,
    /** The 8.3 tools. */
    val tools: List<ToolSpec>,
    /** Same, as a JSON array `[{name, description, parameters}]`. */
    val toolsJson: String,
    /** Non-null on the repair turn: why the previous plan was rejected. */
    val repairError: String?,
    val timeoutMs: Long,
)

data class ToolSpec(val name: String, val description: String, val parametersJson: String)

data class ModelReply(
    /** Native tool calling (Apple FM). */
    val calls: List<ModelToolCall> = emptyList(),
    /** Or raw text; the core extracts `{"calls":[...]}` / a bare array from it (code fences stripped). */
    val text: String = "",
)

data class ModelToolCall(val name: String, val argsJson: String)

class ModelUnavailable(message: String = "model unavailable", cause: Throwable? = null) : Exception(message, cause)
