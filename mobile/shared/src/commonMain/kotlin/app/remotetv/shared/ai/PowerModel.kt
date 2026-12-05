package app.remotetv.shared.ai

import app.remotetv.shared.LocalModel
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ModelToolCall
import app.remotetv.shared.ModelUnavailable
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One chat-completions exchange: POST [url] with [body]; returns (status code, response body). */
fun interface ChatHttp {
    suspend fun post(url: String, body: String): Pair<Int, String>
}

class KtorChatHttp : ChatHttp {
    private val lazyClient = lazy { HttpClient { expectSuccess = false } }
    private val client by lazyClient

    override suspend fun post(url: String, body: String): Pair<Int, String> {
        val resp = client.post(url) { contentType(ContentType.Application.Json); setBody(body) }
        return resp.status.value to resp.bodyAsText()
    }

    fun close() { if (lazyClient.isInitialized()) client.close() }
}

/**
 * "Power mode" (addendum 01): Inkling-2-Mini on a home GPU machine, as an OpenAI-compatible
 * chat-completions server (vLLM from scripts/serve_inkling.sh) over Tailscale or the LAN. The
 * request matches the hub's provider (hub/remotetv/ai/providers/openai_compat.py) with the hub's
 * default config: native tools, tool_choice "auto", temperature 0, max_tokens 1024, thinking off.
 * It sits first in the model chain; the on-device models are the fallback.
 */
class OpenAiCompatModel(
    baseUrl: String,
    val model: String = "inkling-2-mini",
    override val name: String = "power",
    /** Per-request limit (ms), so a slow server leaves time for the on-device models. */
    val timeoutMs: Long = 7_000,
    /** Merged into the request like the hub's `extra_body`. */
    private val extraBody: JsonObject = THINKING_OFF,
    private val http: ChatHttp = KtorChatHttp(),
) : LocalModel {
    val baseUrl: String = baseUrl.trimEnd('/')

    companion object {
        val THINKING_OFF: JsonObject = buildJsonObject {
            put("chat_template_kwargs", buildJsonObject { put("reasoning_effort", "none") })
        }
        private val lenient = Json { ignoreUnknownKeys = true; isLenient = true }

        /** `[{"type":"function","function":{name, description, parameters}}]` (schema.openai_tools). */
        val TOOLS: JsonArray by lazy {
            buildJsonArray {
                for (t in ToolSchema.toolSpecs()) add(buildJsonObject {
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", t.name)
                        put("description", t.description)
                        put("parameters", Json.parseToJsonElement(t.parametersJson))
                    })
                })
            }
        }
    }

    /** Configured = available; an unloaded or offline server fails fast (connection refused). */
    override suspend fun isAvailable(): Boolean = true

    fun buildBody(request: ModelRequest): JsonObject = buildJsonObject {
        put("model", model)
        put("messages", buildJsonArray {
            // Native tool calling: the JSON-text output instructions are for on-device models only.
            val system = request.system.removeSuffix("\n" + ToolSchema.jsonOutputInstructions())
            add(buildJsonObject { put("role", "system"); put("content", system) })
            add(buildJsonObject { put("role", "user"); put("content", request.user) })
            request.repairError?.let { add(buildJsonObject { put("role", "user"); put("content", it) }) }
        })
        put("tools", TOOLS)
        put("max_tokens", 1024)
        put("stream", false)
        put("tool_choice", "auto")
        put("temperature", 0)
        for ((k, v) in extraBody) put(k, v)
    }

    override suspend fun complete(request: ModelRequest): ModelReply {
        val (code, text) = try {
            // A timeout here reaches the planner as a TimeoutCancellationException: kind "timeout".
            withTimeout(minOf(timeoutMs, request.timeoutMs)) {
                http.post("$baseUrl/chat/completions", buildBody(request).toString())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw ModelUnavailable("$name: ${e.message ?: e::class.simpleName}", e)
        }
        if (code != 200) throw ModelUnavailable("$name: HTTP $code: ${text.take(200)}")
        return parseReply(text)
    }

    fun parseReply(text: String): ModelReply {
        val data = runCatching { lenient.parseToJsonElement(text) as JsonObject }.getOrNull()
            ?: throw ModelUnavailable("$name: invalid JSON response")
        val msg = ((data["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject
            ?: throw ModelUnavailable("$name: malformed chat-completions response")
        val calls = (msg["tool_calls"] as? JsonArray).orEmpty().mapNotNull { tc ->
            val fn = (tc as? JsonObject)?.get("function") as? JsonObject ?: return@mapNotNull null
            val args: JsonElement? = fn["arguments"]
            ModelToolCall(
                (fn["name"] as? JsonPrimitive)?.content ?: "",
                when (args) {
                    null, JsonNull -> "{}"
                    is JsonPrimitive -> args.content
                    else -> args.toString()        // some servers send an object, not a string
                },
            )
        }
        val content = (msg["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        return ModelReply(calls = calls, text = if (calls.isEmpty()) content else "")
    }

    fun close() { (http as? KtorChatHttp)?.close() }
}
