package app.remotetv.shared.tv

import app.remotetv.shared.KeyValueStore
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs
import app.remotetv.shared.str
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.URLProtocol
import io.ktor.http.encodedPath
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Per-TV token / certificate pin / learned MAC, kept in the platform [KeyValueStore]. */
class TvTokens(private val store: KeyValueStore, private val host: String) {
    var token: String?
        get() = store.get("tv.token.$host")
        set(v) = store.put("tv.token.$host", v)
    var certSha256: String?
        get() = store.get("tv.cert.$host")
        set(v) = store.put("tv.cert.$host", v)
    var macWireless: String?
        get() = store.get("tv.mac.$host")
        set(v) = store.put("tv.mac.$host", v)
}

/**
 * Samsung WebSocket remote channel and connection manager (hub/remotetv/tv/remote.py, plan 6.2, 8.1).
 * All mutation happens on the driver's serial dispatcher.
 */
internal class RemoteChannel(
    private val cfg: TvConfig,
    private val tokens: TvTokens,
    private val http: () -> HttpClient,
    private val emit: (String, JsonObject) -> Unit,
    private val probe: suspend () -> Boolean,
    private val scope: CoroutineScope,
    private val peerCert: () -> String?,
    private val resetPeerCert: () -> Unit,
) {
    var state: String = ConnState.IDLE
        private set
    var imeOpen = false
    /** +1 per ms.remote.imeStart (a new TV keyboard). */
    var imeSession = 0
        private set
    /** [monoMs] of our last SendInputString. */
    var textSentAt: Long? = null
    var certChanged = false
    var lastRx: Long? = null
    private var ws: DefaultClientWebSocketSession? = null
    private var reader: Job? = null
    private var reconnector: Job? = null
    private val lock = Mutex()
    private var closing = false
    private val waiters = mutableMapOf<String, MutableList<CompletableDeferred<JsonObject>>>()

    val connected: Boolean get() = state == ConnState.CONNECTED && ws != null

    fun hasCredentials(): Boolean = !cfg.tls || !tokens.token.isNullOrEmpty()

    private fun setState(st: String, detail: String = "") {
        if (st != state) {
            state = st
            emit("conn_state", jsonOf("state" to st, "detail" to detail))
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun openWs(): DefaultClientWebSocketSession {
        val name = Base64.encode(cfg.name.encodeToByteArray())
        val tok = if (cfg.tls) tokens.token else null
        resetPeerCert()
        return http().webSocketSession {
            url {
                protocol = if (cfg.tls) URLProtocol.WSS else URLProtocol.WS
                host = cfg.host
                port = cfg.wsPort
                encodedPath = "/api/v2/channels/samsung.remote.control"
                parameters.append("name", name)
                if (!tok.isNullOrEmpty()) parameters.append("token", tok)
            }
        }
    }

    /** Open the remote channel; pairs (Allow prompt) if there is no valid token.
     *  Throws [TvUnreachable] or [PairingException]. */
    suspend fun connect() {
        lock.withLock {
            if (connected) return
            closing = false
            connectLocked()
        }
    }

    private suspend fun connectLocked() {
        setState(ConnState.CONNECTING)
        val hadToken = cfg.tls && !tokens.token.isNullOrEmpty()
        val session: DefaultClientWebSocketSession = try {
            withTimeout(cfg.connectTimeoutMs) { openWs() }
        } catch (e: TimeoutCancellationException) {
            setState(ConnState.UNREACHABLE, "connect timeout")
            throw TvUnreachable("ws connect: timeout")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setState(ConnState.UNREACHABLE, e.message ?: "")
            throw TvUnreachable("ws connect: ${e::class.simpleName}: ${e.message}")
        }
        try {
            checkPin()
            val deadline = monoMs() + cfg.allowTimeoutMs
            var prompted = false
            while (true) {
                val now = monoMs()
                if (now >= deadline) {
                    setState(ConnState.DENIED, ALLOW_TIMED_OUT)
                    throw PairingException(ConnState.DENIED, ALLOW_TIMED_OUT)
                }
                val wait = if (prompted) deadline - now else minOf(cfg.promptDetectMs, deadline - now)
                val res = withTimeoutOrNull(wait) { session.incoming.receiveCatching() }
                if (res == null) {
                    if (!prompted) {
                        prompted = true
                        setState(ConnState.AWAITING_ALLOW, "press Allow on the TV")
                    }
                    continue
                }
                val frame = res.getOrNull()
                if (frame == null) {
                    if (prompted) {
                        setState(ConnState.DENIED, "closed during prompt")
                        throw PairingException(ConnState.DENIED, "TV closed the connection")
                    }
                    setState(ConnState.UNREACHABLE, "closed")
                    throw TvUnreachable("TV closed the connection before connect")
                }
                if (frame !is Frame.Text) continue
                val data = parse(frame.readText()) ?: continue
                val event = data["event"].str
                if (event == "ms.channel.connect") {
                    val token = ((data["data"] as? JsonObject)?.get("token"))?.let {
                        (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                    }
                    if (!token.isNullOrEmpty() && cfg.tls) tokens.token = token
                    learnCert()
                    break
                }
                if (event == "ms.channel.unauthorized" || event == "ms.channel.timeOut") {
                    if (hadToken && !prompted && event == "ms.channel.unauthorized") {
                        tokens.token = null
                        setState(ConnState.UNAUTHORIZED, "stored token refused")
                        throw PairingException(ConnState.UNAUTHORIZED, "stored token refused")
                    }
                    setState(ConnState.DENIED, event)
                    throw PairingException(ConnState.DENIED, event)
                }
                dispatch(data)
            }
        } catch (e: Throwable) {
            try { session.close() } catch (_: Throwable) {}
            throw e
        }
        ws = session
        lastRx = monoMs()
        setState(ConnState.CONNECTED)
        reader = scope.launch { readLoop(session) }
    }

    private suspend fun checkPin() {
        if (!cfg.tls) return
        val fp = peerCert() ?: return
        val pinned = tokens.certSha256 ?: return
        if (pinned == fp) return
        certChanged = true
        emit("cert_changed", jsonOf("expected" to pinned, "got" to fp))
        if (cfg.pinPolicy == "enforce") {
            setState(ConnState.CERT_MISMATCH)
            throw PairingException(ConnState.CERT_MISMATCH, "certificate changed")
        }
    }

    private fun learnCert() {
        if (!cfg.tls) return
        val fp = peerCert() ?: return
        val pinned = tokens.certSha256
        if (pinned != null && pinned != fp) return   // warn policy: keep the old pin until accepted
        certChanged = false
        tokens.certSha256 = fp
    }

    /** Owner confirmed a changed TV certificate (e.g. after a firmware update). */
    fun acceptNewCert() {
        tokens.certSha256 = null
        certChanged = false
    }

    private fun parse(text: String): JsonObject? =
        try { tvJson.parseToJsonElement(text) as? JsonObject } catch (e: Exception) { null }

    private suspend fun readLoop(session: DefaultClientWebSocketSession) {
        try {
            for (frame in session.incoming) {
                if (frame is Frame.Text) {
                    lastRx = monoMs()
                    val data = parse(frame.readText()) ?: continue
                    dispatch(data)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // reader error: treated as a drop below
        }
        if (ws === session) {
            ws = null
            imeOpen = false
            if (!closing) {
                setState(ConnState.DEGRADED, "connection dropped")
                startReconnect()
            }
        }
    }

    private fun dispatch(data: JsonObject) {
        val event = data["event"].str ?: ""
        when (event) {
            "ms.remote.imeStart" -> { imeOpen = true; imeSession++; textSentAt = null }
            "ms.remote.imeEnd" -> imeOpen = false
            // 2020 TU7000: typed text is committed at once and the field closes, with imeDone and no
            // imeEnd. imeDone also comes when a keyboard opens, so only one soon after our text counts.
            "ms.remote.imeDone" -> {
                val sent = textSentAt
                if (sent != null && monoMs() - sent <= TEXT_COMMIT_WINDOW_MS) { imeOpen = false; textSentAt = null }
            }
        }
        waiters.remove(event)?.forEach { it.complete(data) }
        emit(event, data)
    }

    suspend fun waitEvent(event: String, timeoutMs: Long, before: suspend () -> Unit = {}): JsonObject? {
        val d = CompletableDeferred<JsonObject>()
        waiters.getOrPut(event) { mutableListOf() }.add(d)
        try {
            before()
            return withTimeoutOrNull(timeoutMs) { d.await() }
        } finally {
            waiters[event]?.let { it.remove(d); if (it.isEmpty()) waiters.remove(event) }
        }
    }

    private fun startReconnect() {
        if (!cfg.autoReconnect || closing || !hasCredentials()) return
        if (reconnector?.isActive == true) return
        reconnector = scope.launch { reconnectLoop() }
    }

    private suspend fun reconnectLoop() {
        var silent = 0
        // A TV that is still booting (2020 TU7000 after a cold boot) opens the socket and says nothing,
        // which looks like an Allow prompt that timed out. With a stored token that is not a refusal:
        // try again, a few times (a real prompt would come back each time).
        fun keepTrying(e: PairingException) =
            e.state == ConnState.DENIED && e.detail == ALLOW_TIMED_OUT && hasCredentials() && ++silent < SILENT_CONNECT_LIMIT
        for (d in cfg.reconnectBackoffMs) {
            delay(d)
            if (closing || connected) return
            try { connect(); return } catch (e: PairingException) { if (!keepTrying(e)) return } catch (e: TvUnreachable) { continue }
        }
        setState(ConnState.UNREACHABLE, "asleep or off network")
        while (!closing && cfg.autoReconnect) {
            delay(cfg.sleepPollMs)
            if (connected) return
            if (probe()) {
                try { connect(); return } catch (e: PairingException) { if (!keepTrying(e)) return } catch (e: TvUnreachable) { continue }
            }
        }
    }

    /** Throws [NotConnected] if nothing could have reached the TV. */
    suspend fun send(msg: JsonObject) {
        val s = ws
        if (s == null || state != ConnState.CONNECTED) throw NotConnected(state)
        try {
            s.send(Frame.Text(msg.toString()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw NotConnected("write failed: ${e.message}")
        }
    }

    suspend fun close() {
        closing = true
        for (j in listOf(reconnector, reader)) if (j != null && j.isActive) j.cancelAndJoin()
        val s = ws
        ws = null
        if (s != null) try { s.close() } catch (_: Throwable) {}
        setState(ConnState.CLOSED)
    }

    /** Close the socket as if the network dropped (tests). */
    suspend fun dropForTest() {
        ws?.let { try { it.close() } catch (_: Throwable) {} }
    }
}

/** ms.remote.imeDone this soon after our SendInputString means the TV took the text and closed the field. */
internal const val TEXT_COMMIT_WINDOW_MS = 2000L

/** The detail of the [PairingException] thrown when the TV said nothing for [TvConfig.allowTimeoutMs]. */
internal const val ALLOW_TIMED_OUT = "allow prompt timed out"

/** Reconnects give up after this many silent sockets in a row with a stored token (each takes
 *  [TvConfig.allowTimeoutMs]; a cold-booting TU7000 was silent for under 35 s). */
internal const val SILENT_CONNECT_LIMIT = 4
