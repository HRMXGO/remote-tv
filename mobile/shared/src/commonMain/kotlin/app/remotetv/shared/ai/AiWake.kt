package app.remotetv.shared.ai

import io.ktor.client.HttpClient
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * AI on demand (port of hub/remotetv/ai/wake.py; deploy/spark/README.md). The home GPU machine's
 * "AI manager" loads the model only while someone has the remote open and unloads it after its
 * own idle time:
 *
 *     POST {url}/wake   -> {"state": "off"|"starting"|"ready"|"failed", "since": <unix s>, "detail": "..."}
 *                          idempotent: starts the model if it isn't running and resets the idle timer
 *     GET  {url}/status -> the same answer, no side effects
 *
 * A manager that can't be reached (machine off or offline, timeout, error, garbled answer) is
 * "unreachable". The brain wakes it when the remote opens and every keepalive while the app is in
 * the foreground (RemoteBrain.setForeground); the planner wakes it when a sentence needed the AI
 * and no model answered.
 */
object AiWake {
    val STATES = listOf("off", "starting", "ready", "failed")
    const val UNREACHABLE = "unreachable"
    /** RemoteBrain's `ai` state when no AI manager is configured (the model is assumed always on). */
    const val NONE = "none"

    private const val WAKING = "The AI is waking up (a couple of minutes). Simple commands like \"open netflix\" work now."

    /** Shown instead of [UNREACHABLE_MESSAGE] when no model answered and the brain just asked the
     *  AI machine to start it, keyed by the state wake() returned. Same text as the hub. */
    val MESSAGES: Map<String, String> = linkedMapOf(
        "off" to WAKING,
        "starting" to WAKING,
        "ready" to "The AI just became ready. Please try again.",
        "failed" to "The AI couldn't start. Simple commands like \"open netflix\" still work.",
        UNREACHABLE to "The AI computer is off or offline. Simple commands like \"open netflix\" still work.",
    )

    fun message(state: String): String = MESSAGES[state] ?: MESSAGES.getValue(UNREACHABLE)
}

/** One HTTP exchange with the AI manager: (status code, body). Throws on transport errors. */
fun interface AiHttp {
    suspend fun call(method: String, url: String): Pair<Int, String>
}

/** [AiHttp] on Ktor (OkHttp on Android/JVM, Darwin on iOS). Plain HTTP over Tailscale or the LAN. */
class KtorAiHttp : AiHttp {
    private val lazyClient = lazy { HttpClient { expectSuccess = false } }
    private val client by lazyClient

    override suspend fun call(method: String, url: String): Pair<Int, String> {
        val resp = client.request(url) {
            this.method = HttpMethod.parse(method)
            if (method == "POST") setBody("")
        }
        return resp.status.value to resp.bodyAsText()
    }

    fun close() { if (lazyClient.isInitialized()) client.close() }
}

/**
 * Client for the AI manager. [wake] and [status] return the state, or "unreachable", and never
 * throw (cancellation aside); each call takes at most [timeoutMs] (or the timeout given). The last
 * answer is kept in [state] / [detail] / [since] (the manager's clock, unix s).
 */
class AiWaker(
    url: String,
    val keepaliveMs: Long = 300_000,
    val timeoutMs: Long = 3_000,
    /** The brain keeps it awake this long after the last command (hub: `[ai.wake] active_window_s`). */
    val activeWindowMs: Long = 1_800_000,
    private val http: AiHttp = KtorAiHttp(),
) {
    val url: String = url.trimEnd('/')
    /** Called with the new state when it changes. */
    var onChange: ((String) -> Unit)? = null
    var state: String = "off"           // until the manager first answers
        private set
    var detail: String = ""
        private set
    var since: Double? = null
        private set

    suspend fun wake(timeoutMs: Long? = null): String = call("POST", "/wake", timeoutMs)

    suspend fun status(timeoutMs: Long? = null): String = call("GET", "/status", timeoutMs)

    private suspend fun call(method: String, path: String, timeout: Long?): String {
        val data: JsonObject = try {
            val (code, body) = withTimeout(timeout ?: timeoutMs) { http.call(method, url + path) }
            if (code != 200) throw IllegalStateException("HTTP $code")
            val obj = Json.parseToJsonElement(body) as? JsonObject
                ?: throw IllegalStateException("unexpected answer ${body.take(80)}")
            val st = (obj["state"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (st !in AiWake.STATES) throw IllegalStateException("unexpected answer ${body.take(80)}")
            obj
        } catch (e: TimeoutCancellationException) {
            record(AiWake.UNREACHABLE, "timed out")
            return AiWake.UNREACHABLE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {   // refused, DNS, HTTP errors, bad JSON: all "unreachable"
            record(AiWake.UNREACHABLE, (e.message ?: e::class.simpleName ?: "error").take(200))
            return AiWake.UNREACHABLE
        }
        val st = (data["state"] as JsonPrimitive).content
        val det = (data["detail"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        record(st, det.take(200), (data["since"] as? JsonPrimitive)?.doubleOrNull)
        return state
    }

    private fun record(newState: String, newDetail: String, newSince: Double? = null) {
        val prev = state
        state = newState; detail = newDetail; since = newSince
        if (newState != prev) runCatching { onChange?.invoke(newState) }
    }

    fun close() { (http as? KtorAiHttp)?.close() }
}
