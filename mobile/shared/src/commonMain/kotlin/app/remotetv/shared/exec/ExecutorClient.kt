package app.remotetv.shared.exec

import app.remotetv.shared.core.ExecReply
import app.remotetv.shared.core.ExecutorPort
import app.remotetv.shared.int
import app.remotetv.shared.long
import app.remotetv.shared.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

/** Error codes that prove the action never reached the TV (plan 4.6, 8.4). */
val NOT_DELIVERED: Set<String> = setOf(
    "E_PROTO", "E_BAD_ARG", "E_EXPIRED", "E_SEQ", "E_BUSY", "E_RATE", "E_UNSUPPORTED",
    "E_USB_DOWN", "E_CEC_UNCONFIGURED", "E_PRIV",
)

val NO_CAPS: Map<String, Boolean> = linkedMapOf(
    "kbd" to false, "mouse" to false, "consumer" to false, "cec" to false, "ir_tx" to false,
    "ir_rx" to false, "wol" to false, "hdmi_out" to false, "usb_rebind" to false,
)

val PROTO_VERSIONS = listOf(1)

fun deliveryOf(err: String?): String = when {
    err == null -> "done"
    err in NOT_DELIVERED -> "not_delivered"
    else -> "ambiguous"
}

internal fun fail(err: String, msg: String, delivery: String? = null) =
    ExecReply(ok = false, err = err, msg = msg, delivery = delivery ?: deliveryOf(err))

/** An executor reply plus the executor-clock timestamps (µs). */
data class ExecResult(val reply: ExecReply, val rxUs: Long? = null, val doneUs: Long? = null)

/** Asynchronous executor event (`k: "evt"`). */
data class ExecEvent(val ev: String, val d: JsonObject, val sub: Int, val n: Int?)

/** Expected executor-side run time of an op, used to size the reply wait (as Python). */
internal fun expectedExecMs(op: String, args: JsonObject): Long = when (op) {
    "hid.seq" -> {
        val keys = (args["keys"] as? JsonArray)?.size ?: 0
        (keys * (100 + (args["interval_ms"].int ?: 0))).toLong()
    }
    "cec.tx" -> (args["timeout_ms"].int ?: 1000) + 2000L
    "cec.claim", "cec.release" -> 6000
    "ir.learn" -> (args["timeout_ms"].int ?: 5000).toLong()
    "ir.tx" -> 1500L + (args["repeat"].int ?: 0) * 110L
    "usb.rebind" -> 8000
    "wol.tx" -> (args["count"].int ?: 3).toLong() * (args["interval_ms"].int ?: 100)
    else -> 500
}

private class ConnectionLost(why: String) : Exception(why)

/**
 * Brain-side executor client (plan 8.4) over any [ExecTransport]. Port of
 * hub/remotetv/execclient/client.py: connects lazily, reconnects on the next call,
 * `hello` first, `seq` strictly increasing per connection, replies matched by `id`.
 * [call] never throws.
 */
class ExecutorClient(
    private val transportFactory: () -> ExecTransport,
    val connectTimeoutMs: Long = 2000,
    val replySlackMs: Long = 2000,
) : ExecutorPort {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private var transport: ExecTransport? = null
    private var rxJob: Job? = null
    private val pending = mutableMapOf<String, CompletableDeferred<JsonObject>>()
    private val pendingLock = Mutex()
    private var seq = 0L
    private var ids = 0L
    private val prefix = Random.nextBytes(4).toHex()
    private var hello: JsonObject? = null
    private val handlers = mutableListOf<(String, JsonObject, Int) -> Unit>()
    private val wantSubs = mutableListOf<String>()
    private val _events = MutableSharedFlow<ExecEvent>(extraBufferCapacity = 256)

    /** Events from subscriptions (`cec.rx`, `cec.state`, `usb.state`, `overflow`, ...). */
    val events: SharedFlow<ExecEvent> get() = _events

    var lastTransport: ExecTransport? = null
        private set

    val connected: Boolean get() = transport?.isOpen == true && hello != null

    fun onEvent(handler: (ev: String, d: JsonObject, sub: Int) -> Unit) { handlers += handler }

    suspend fun connect(): Boolean = lock.withLock { ensure() }

    override suspend fun close() {
        lock.withLock { teardown("closed") }
    }

    /** Close and stop the client's background scope (no reuse afterwards). */
    suspend fun shutdown() { close(); scope.cancel() }

    override suspend fun capabilities(): Map<String, Boolean> {
        val ok = lock.withLock { ensure() }
        val h = hello
        if (!ok || h == null) return NO_CAPS
        val caps = h["caps"] as? JsonObject ?: return NO_CAPS
        return caps.mapValues { (_, v) -> (v as? JsonPrimitive)?.content == "true" }
    }

    /** The executor's `hello` result (`proto`, `caps`, `limits`, `clock_us`, `backend`), or null. */
    suspend fun helloInfo(): JsonObject? {
        lock.withLock { ensure() }
        return hello
    }

    /** kind: "cec" or "status". Re-subscribed automatically after reconnect. */
    suspend fun subscribe(kind: String): ExecReply {
        val op = "$kind.subscribe"
        val res = call(op, JsonObject(emptyMap()))
        if (res.ok && op !in wantSubs) wantSubs += op
        return res
    }

    override suspend fun call(op: String, args: JsonObject, ttlMs: Int): ExecReply = callTimed(op, args, ttlMs).reply

    suspend fun callTimed(op: String, args: JsonObject, ttlMs: Int = 1500): ExecResult {
        val fut: CompletableDeferred<JsonObject>
        try {
            fut = lock.withLock {
                if (!ensure()) {
                    return ExecResult(fail("E_CONN", "executor unreachable at ${lastTransport?.description ?: "?"}", "not_delivered"))
                }
                when (val r = sendReq(op, args, ttlMs)) {
                    is ExecReply -> return ExecResult(r)
                    else -> @Suppress("UNCHECKED_CAST") (r as CompletableDeferred<JsonObject>)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return ExecResult(fail("E_CONN", "send failed: ${e.message}", "ambiguous"))
        }
        val waitMs = ttlMs + expectedExecMs(op, args) + replySlackMs
        val frame = try {
            withTimeoutOrNull(waitMs) { fut.await() }
        } catch (e: ConnectionLost) {
            return ExecResult(fail("E_CONN", "connection lost: ${e.message}", "ambiguous"))
        } ?: return ExecResult(fail("E_TIMEOUT", "no reply to $op within ${waitMs / 1000.0}s", "ambiguous"))
        return result(frame)
    }

    // ---------- internals
    private fun result(frame: JsonObject): ExecResult {
        val ok = frame["ok"]?.let { (it as? JsonPrimitive)?.content == "true" } ?: false
        val r = frame["r"] as? JsonObject ?: JsonObject(emptyMap())
        val reply = if (ok) ExecReply(true, r, null, null, "done") else {
            val err = frame["err"].str ?: "E_INTERNAL"
            ExecReply(false, r, err, frame["msg"].str ?: "", deliveryOf(err))
        }
        return ExecResult(reply, frame["rx_us"].long, frame["done_us"].long)
    }

    /** Returns either a CompletableDeferred (frame written) or an ExecReply (failed before/while writing). */
    private suspend fun sendReq(op: String, args: JsonObject, ttlMs: Int): Any {
        val t = transport ?: return fail("E_CONN", "not connected", "not_delivered")
        val rid = "$prefix-${++ids}"
        seq += 1
        val frame = buildJsonObject {
            put("k", "req"); put("id", rid); put("seq", seq); put("op", op); put("ttl_ms", ttlMs); put("a", args)
        }
        val body = try { Framing.body(frame) } catch (e: FrameError) {
            return fail("E_BAD_ARG", "frame above 16 KiB", "not_delivered")
        }
        val fut = CompletableDeferred<JsonObject>()
        pendingLock.withLock { pending[rid] = fut }
        try {
            t.send(body)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            pendingLock.withLock { pending.remove(rid) }
            teardown(e.message ?: "write failed")
            return fail("E_CONN", "write failed: ${e.message}", "ambiguous")
        }
        return fut
    }

    private suspend fun ensure(): Boolean {
        if (connected) return true
        teardown("reconnect")
        val t = transportFactory()
        lastTransport = t
        try {
            withTimeout(connectTimeoutMs + 500) { t.connect() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) { runCatching { t.close() }; return false }
            throw e
        } catch (e: Exception) {
            runCatching { t.close() }
            lastError = e.message
            return false
        }
        transport = t
        seq = 0
        rxJob = scope.launch { rxLoop(t) }
        val nonce = Random.nextBytes(8).toHex()
        val r = sendReq("hello", buildJsonObject {
            put("proto", JsonArray(PROTO_VERSIONS.map { JsonPrimitive(it) })); put("nonce", nonce)
        }, 5000)
        @Suppress("UNCHECKED_CAST")
        val fut = r as? CompletableDeferred<JsonObject> ?: return false
        val frame = try {
            withTimeoutOrNull(connectTimeoutMs + 1000) { fut.await() }
        } catch (e: ConnectionLost) { null }
        if (frame == null) { teardown("hello failed"); return false }
        if (frame["ok"]?.let { (it as? JsonPrimitive)?.content } != "true") {
            lastError = "hello refused: ${frame["err"].str} ${frame["msg"].str}"
            teardown("hello refused")
            return false
        }
        hello = frame["r"] as? JsonObject ?: JsonObject(emptyMap())
        for (op in wantSubs.toList()) sendReq(op, JsonObject(emptyMap()), 5000)   // replies resolve unawaited futures
        return true
    }

    /** Last connect/hello failure message, for diagnostics (e.g. a TLS pin mismatch). */
    var lastError: String? = null
        private set

    private suspend fun teardown(why: String) {
        hello = null
        val t = transport
        transport = null
        rxJob?.cancel()
        rxJob = null
        if (t != null) runCatching { t.close() }
        failPending(why)
    }

    private suspend fun failPending(why: String) {
        val all = pendingLock.withLock { pending.values.toList().also { pending.clear() } }
        for (f in all) if (!f.isCompleted) f.completeExceptionally(ConnectionLost(why))
    }

    private suspend fun rxLoop(t: ExecTransport) {
        try {
            while (true) {
                val payload = t.receive() ?: break
                val frame = Framing.decode(payload)
                when (frame["k"].str) {
                    "res" -> {
                        val id = frame["id"].str
                        val fut = pendingLock.withLock { pending.remove(id) }
                        fut?.complete(frame)
                    }
                    "evt" -> dispatch(frame)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            lastError = "connection closed: ${e.message}"
        }
        // Connection ended by the peer: drop it so the next call reconnects.
        if (transport === t) {
            hello = null
            transport = null
            runCatching { t.close() }
        }
        failPending("connection lost")
    }

    private fun dispatch(frame: JsonObject) {
        val ev = ExecEvent(frame["ev"].str ?: "", frame["d"] as? JsonObject ?: JsonObject(emptyMap()),
            frame["sub"].int ?: 0, frame["n"].int)
        _events.tryEmit(ev)
        for (h in handlers.toList()) runCatching { h(ev.ev, ev.d, ev.sub) }
    }
}

/** No executor configured (network-only phone): every op is E_UNSUPPORTED, not delivered. */
class NullExecutorClient : ExecutorPort {
    override suspend fun call(op: String, args: JsonObject, ttlMs: Int): ExecReply =
        fail("E_UNSUPPORTED", "no executor configured", "not_delivered")
    override suspend fun capabilities(): Map<String, Boolean> = NO_CAPS
    override suspend fun close() {}
}

internal fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
