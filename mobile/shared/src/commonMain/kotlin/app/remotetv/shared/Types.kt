package app.remotetv.shared

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject

/** Result statuses (plan 4.7). Every step and request ends with exactly one. */
enum class Status(val wire: String) {
    VERIFIED("verified"),
    SENT_UNVERIFIED("sent_unverified"),
    FAILED("failed"),
    UNSUPPORTED("unsupported"),
    NEEDS_CONFIRMATION("needs_confirmation"),
    CANCELLED("cancelled");

    companion object {
        fun fromWire(s: String): Status = entries.first { it.wire == s }
    }
}

/** One call from the closed tool set (plan 8.3). */
data class ToolCall(val name: String, val args: JsonObject = JsonObject(emptyMap())) {
    override fun toString(): String = "$name$args"
}

/** Internal step result (Python `interfaces.StepResult`). */
data class StepResult(
    val tool: ToolCall,
    val status: Status,
    val channel: String? = null,
    val detail: String = "",
    val data: JsonObject = JsonObject(emptyMap()),
)

/** Plan 4.4. Unknown fields are null. `evidence` maps field -> "strong" | "weak". */
data class TVState(
    val power: String? = null,      // "on" | "off" | "standby" | "art" | null
    val volume: Int? = null,
    val muted: Boolean? = null,
    val app: String? = null,
    val source: String? = null,
    val evidence: Map<String, String> = emptyMap(),
)

data class AppInfo(val appId: String, val name: String)

data class InputPort(val port: String, val label: String? = null)

fun interface Closeable { fun close() }

/** Platform secure storage (TV token, gadget pin). */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

class MemoryStore : KeyValueStore {
    private val m = mutableMapOf<String, String>()
    override fun get(key: String): String? = m[key]
    override fun put(key: String, value: String?) { if (value == null) m.remove(key) else m[key] = value }
}

// ---- small JSON helpers used across the core -------------------------------------------
fun jsonOf(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in pairs) put(k, toJsonElement(v))
}

fun toJsonElement(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is String -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to toJsonElement(x) })
    is Iterable<*> -> kotlinx.serialization.json.JsonArray(v.map { toJsonElement(it) })
    is Array<*> -> kotlinx.serialization.json.JsonArray(v.map { toJsonElement(it) })
    else -> JsonPrimitive(v.toString())
}

val JsonElement?.str: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
val JsonElement?.int: Int? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
val JsonElement?.long: Long? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
val JsonElement?.bool: Boolean? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
val JsonElement?.isNull: Boolean get() = this == null || this is JsonNull

/** Monotonic milliseconds. */
expect fun monoMs(): Long
/** Wall-clock milliseconds since epoch. */
expect fun wallMs(): Long
