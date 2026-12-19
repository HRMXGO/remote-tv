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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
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
    private var connectingSession: DefaultClientWebSocketSession? = null
    private var reader: Job? = null
    private var reconnector: Job? = null
    private val lock = Mutex()
    private var closing = false
    private var autoConnectBlocked = false
    private var silentAttempts = 0
    private var freshBoot = false
    private var savedSilentStaysOffline = !cfg.silentExhaustionDenied
    private var inFlight: InFlightConnect? = null
    private val waiters = mutableMapOf<String, MutableList<CompletableDeferred<JsonObject>>>()

    private class InFlightConnect(
        val allowPairing: Boolean,
        val deferred: CompletableDeferred<Result<Unit>>,
        var waiters: Int = 0,
        var job: Job? = null,
        var cancelling: Boolean = false,
    )

    val connected: Boolean get() = state == ConnState.CONNECTED && ws != null

    fun hasCredentials(): Boolean = !cfg.tls || !tokens.token.isNullOrEmpty()

    private fun silentLimitLocked(): Int =
        if (savedSilentStaysOffline && !freshBoot) minOf(1, cfg.savedSilentLimit) else cfg.savedSilentLimit

    private fun explicitInProgressLocked(): Boolean =
        inFlight?.let { it.allowPairing && !it.cancelling && !it.deferred.isCompleted } == true

    private fun recordSilentAttemptLocked(detail: String): String {
        silentAttempts++
        val exhausted = silentAttempts >= silentLimitLocked()
        if (exhausted) freshBoot = false
        return if (exhausted && !savedSilentStaysOffline) {
            setState(ConnState.DENIED, ALLOW_TIMED_OUT)
            ConnState.DENIED
        } else {
            setState(ConnState.UNREACHABLE, detail)
            ConnState.UNREACHABLE
        }
    }

    suspend fun setSavedOnlyPolicy(enabled: Boolean) {
        lock.withLock { savedSilentStaysOffline = enabled }
    }

    suspend fun noteFreshBootEvidenceNow() {
        lock.withLock {
            if (!autoConnectBlocked && !connected) {
                silentAttempts = 0
                freshBoot = true
            }
        }
    }

    fun noteFreshBootEvidence() {
        scope.launch { noteFreshBootEvidenceNow() }
    }

    private fun setState(st: String, detail: String = "") {
        if (st != state) {
            state = st
            emit("conn_state", jsonOf("state" to st, "detail" to detail))
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun openWs(token: String?): DefaultClientWebSocketSession {
        val name = Base64.encode(cfg.name.encodeToByteArray())
        resetPeerCert()
        return http().webSocketSession {
            url {
                protocol = if (cfg.tls) URLProtocol.WSS else URLProtocol.WS
                host = cfg.host
                port = cfg.wsPort
                encodedPath = "/api/v2/channels/samsung.remote.control"
                parameters.append("name", name)
                if (!token.isNullOrEmpty()) parameters.append("token", token)
            }
        }
    }

    /** Open the remote channel. When [allowPairing] is false, credentials and retry policy are
     *  enforced under lock, silent connects never enter the pairing UI, and concurrent callers
     *  share the single in-flight handshake. Throws [TvUnreachable] or [PairingException]. */
    @OptIn(DelicateCoroutinesApi::class)
    suspend fun connect(allowPairing: Boolean = true) {
        while (true) {
            var flightToWait: InFlightConnect? = null
            var waitForCleanupOnly = false
            var escalateOnFailure = false
            lock.withLock {
                if (closing) throw TvUnreachable("channel closed")
                if (connected) return
                val existing = inFlight
                if (existing != null && !existing.deferred.isCompleted && existing.cancelling) {
                    flightToWait = existing
                    waitForCleanupOnly = true
                } else {
                    if (allowPairing) {
                        autoConnectBlocked = false
                        silentAttempts = 0
                        freshBoot = false
                    } else {
                        if (autoConnectBlocked || state in BLOCKED_AUTO_STATES) {
                            throw PairingException(state, "automatic connect blocked")
                        }
                        if (silentAttempts >= silentLimitLocked()) {
                            val st = if (savedSilentStaysOffline) ConnState.UNREACHABLE else ConnState.DENIED
                            if (!explicitInProgressLocked()) {
                                setState(st, "silent connect limit reached")
                            }
                            throw PairingException(st, ALLOW_TIMED_OUT)
                        }
                        // Do not join an in-flight explicit pairing without stored credentials.
                        if (existing != null && !existing.deferred.isCompleted && existing.allowPairing && !hasCredentials()) {
                            throw PairingException(ConnState.NEEDS_PAIRING, "no stored token")
                        }
                    }
                    if (existing != null && !existing.deferred.isCompleted) {
                        existing.waiters++
                        flightToWait = existing
                        escalateOnFailure = allowPairing && !existing.allowPairing
                    } else {
                        val created = InFlightConnect(allowPairing, CompletableDeferred(), waiters = 1)
                        inFlight = created
                        val job = scope.launch(start = CoroutineStart.ATOMIC) { runConnectFlight(created) }
                        created.job = job
                        job.invokeOnCompletion {
                            created.deferred.complete(Result.failure(TvUnreachable("cancelled")))
                        }
                        flightToWait = created
                    }
                }
            }
            val flight = flightToWait!!
            if (waitForCleanupOnly) {
                flight.deferred.await()
                continue
            }
            val outcome = try {
                flight.deferred.await()
            } catch (e: CancellationException) {
                val jobToCancel = withContext(NonCancellable) {
                    lock.withLock {
                        flight.waiters--
                        if (flight.waiters <= 0 && !flight.deferred.isCompleted && inFlight === flight) {
                            flight.cancelling = true
                            flight.job
                        } else null
                    }
                }
                jobToCancel?.cancel()
                throw e
            }
            if (outcome.isSuccess) return
            val err = outcome.exceptionOrNull()!!
            if (escalateOnFailure && !closing) continue
            throw err
        }
    }

    private suspend fun runConnectFlight(flight: InFlightConnect) {
        var session: DefaultClientWebSocketSession? = null
        var wsOpened = false
        var handshakeResolved = false
        var result: Result<Unit>? = null
        try {
            coroutineContext.ensureActive()
            val sentToken: String? = lock.withLock {
                if (closing) throw TvUnreachable("channel closed")
                val tok = if (cfg.tls) tokens.token else null
                if (!flight.allowPairing) {
                    if (autoConnectBlocked || state in BLOCKED_AUTO_STATES) {
                        throw PairingException(state, "automatic connect blocked")
                    }
                    if (cfg.tls && tok.isNullOrEmpty()) {
                        if (!explicitInProgressLocked() && state in RECOVERABLE_UNPAIRED_STATES) {
                            setState(ConnState.NEEDS_PAIRING, "no stored token")
                        }
                        throw PairingException(ConnState.NEEDS_PAIRING, "no stored token")
                    }
                    if (silentAttempts >= silentLimitLocked()) {
                        val st = if (savedSilentStaysOffline) ConnState.UNREACHABLE else ConnState.DENIED
                        setState(st, "silent connect limit reached")
                        throw PairingException(st, ALLOW_TIMED_OUT)
                    }
                }
                setState(ConnState.CONNECTING)
                tok
            }
            val hadToken = cfg.tls && !sentToken.isNullOrEmpty()
            val opened: DefaultClientWebSocketSession = try {
                withTimeout(cfg.connectTimeoutMs) { openWs(sentToken) }
            } catch (e: TimeoutCancellationException) {
                lock.withLock { if (!closing) setState(ConnState.UNREACHABLE, "connect timeout") }
                throw TvUnreachable("ws connect: timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val errKind = e::class.simpleName ?: "connect failed"
                lock.withLock { if (!closing) setState(ConnState.UNREACHABLE, errKind) }
                throw TvUnreachable("ws connect: $errKind")
            }
            session = opened
            wsOpened = true
            lock.withLock {
                if (closing) throw TvUnreachable("channel closed")
                connectingSession = opened
            }
            val pinnedCert = checkPin()
            val handshakeBudget = if (flight.allowPairing) cfg.allowTimeoutMs
                else minOf(cfg.savedConnectTimeoutMs, cfg.allowTimeoutMs)
            val deadline = monoMs() + handshakeBudget
            var prompted = false
            while (true) {
                val now = monoMs()
                if (now >= deadline) {
                    if (flight.allowPairing) {
                        lock.withLock {
                            handshakeResolved = true
                            if (!closing) {
                                autoConnectBlocked = true
                                setState(ConnState.DENIED, ALLOW_TIMED_OUT)
                            }
                        }
                        throw PairingException(ConnState.DENIED, ALLOW_TIMED_OUT)
                    } else {
                        val nextState = lock.withLock {
                            handshakeResolved = true
                            if (closing) ConnState.CLOSED else recordSilentAttemptLocked("TV did not respond")
                        }
                        if (nextState == ConnState.CLOSED) throw TvUnreachable("channel closed")
                        throw PairingException(nextState, ALLOW_TIMED_OUT)
                    }
                }
                val wait = if (flight.allowPairing && !prompted) {
                    minOf(cfg.promptDetectMs, deadline - now)
                } else {
                    deadline - now
                }
                val res = withTimeoutOrNull(wait) { opened.incoming.receiveCatching() }
                if (res == null) {
                    if (flight.allowPairing && !prompted) {
                        prompted = true
                        lock.withLock {
                            if (!closing) setState(ConnState.AWAITING_ALLOW, "press Allow on the TV")
                        }
                    }
                    continue
                }
                val frame = res.getOrNull()
                if (frame == null) {
                    handshakeResolved = true
                    if (flight.allowPairing && prompted) {
                        lock.withLock {
                            if (!closing) {
                                autoConnectBlocked = true
                                setState(ConnState.DENIED, "closed during prompt")
                            }
                        }
                        throw PairingException(ConnState.DENIED, "TV closed the connection")
                    }
                    lock.withLock { if (!closing) setState(ConnState.UNREACHABLE, "closed") }
                    throw TvUnreachable("TV closed the connection before connect")
                }
                if (frame !is Frame.Text) continue
                val data = parse(frame.readText()) ?: continue
                val event = data["event"].str
                if (event == "ms.channel.connect") {
                    handshakeResolved = true
                    val token = ((data["data"] as? JsonObject)?.get("token"))?.let {
                        (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                    }
                    if (!token.isNullOrEmpty() && cfg.tls && token != sentToken) tokens.token = token
                    learnCert(pinnedCert)
                    break
                }
                if (event == "ms.channel.unauthorized" || event == "ms.channel.timeOut") {
                    handshakeResolved = true
                    val errState = lock.withLock {
                        if (closing) return@withLock ConnState.CLOSED
                        autoConnectBlocked = true
                        if (hadToken && event == "ms.channel.unauthorized" && (!prompted || !flight.allowPairing)) {
                            tokens.token = null
                            setState(ConnState.UNAUTHORIZED, "stored token refused")
                            ConnState.UNAUTHORIZED
                        } else {
                            setState(ConnState.DENIED, event)
                            ConnState.DENIED
                        }
                    }
                    if (errState == ConnState.CLOSED) throw TvUnreachable("channel closed")
                    val detail = if (errState == ConnState.UNAUTHORIZED) "stored token refused" else event
                    throw PairingException(errState, detail)
                }
                dispatch(data)
            }
            lock.withLock {
                if (closing) throw TvUnreachable("channel closed")
                connectingSession = null
                ws = opened
                lastRx = monoMs()
                silentAttempts = 0
                freshBoot = false
                autoConnectBlocked = false
                setState(ConnState.CONNECTED)
                reader = scope.launch { readLoop(opened) }
                if (inFlight === flight) inFlight = null
            }
            session = null
            result = Result.success(Unit)
        } catch (e: Throwable) {
            result = Result.failure(e)
            if (e is CancellationException) throw e
        } finally {
            withContext(NonCancellable) {
                val toClose = session
                if (toClose != null) try { toClose.close() } catch (_: Throwable) {}
                lock.withLock {
                    if (toClose != null && connectingSession === toClose) connectingSession = null
                    if (inFlight === flight) inFlight = null
                    if (!closing && !flight.allowPairing && wsOpened && !handshakeResolved &&
                        result?.exceptionOrNull() is CancellationException) {
                        recordSilentAttemptLocked("cancelled")
                    } else if (ws == null && (state == ConnState.CONNECTING || state == ConnState.AWAITING_ALLOW)) {
                        setState(if (closing) ConnState.CLOSED else ConnState.UNREACHABLE, if (closing) "closed" else "cancelled")
                    }
                }
                flight.deferred.complete(result ?: Result.failure(TvUnreachable("cancelled")))
            }
        }
    }

    private suspend fun checkPin(): String? {
        if (!cfg.tls) return null
        val fp = peerCert() ?: return null
        val pinned = tokens.certSha256 ?: return null
        if (pinned == fp) return pinned
        certChanged = true
        emit("cert_changed", jsonOf("expected" to pinned, "got" to fp))
        if (cfg.pinPolicy == "enforce") {
            lock.withLock {
                autoConnectBlocked = true
                setState(ConnState.CERT_MISMATCH)
            }
            throw PairingException(ConnState.CERT_MISMATCH, "certificate changed")
        }
        return pinned
    }

    private fun learnCert(pinned: String?) {
        if (!cfg.tls) return
        val fp = peerCert() ?: return
        if (pinned != null) {
            if (pinned == fp) certChanged = false
            return   // unchanged pin (skip rewrite) or warn policy (keep old pin until accepted)
        }
        certChanged = false
        tokens.certSha256 = fp
    }

    /** Owner confirmed a changed TV certificate (e.g. after a firmware update). */
    fun acceptNewCert() {
        tokens.certSha256 = null
        certChanged = false
        if (state == ConnState.CERT_MISMATCH) {
            autoConnectBlocked = false
            setState(ConnState.IDLE, "certificate accepted")
        }
    }

    /** Verify an existing connected session is healthy; drops half-open sockets to DEGRADED. */
    @OptIn(DelicateCoroutinesApi::class)
    suspend fun checkLiveness(timeoutMs: Long = 1500L): Boolean {
        val session = lock.withLock {
            if (closing) return false
            val s = ws
            if (state != ConnState.CONNECTED || s == null) return false
            if (!s.isActive || s.incoming.isClosedForReceive || s.outgoing.isClosedForSend) {
                dropDeadSessionLocked(s, "socket closed")
                return false
            }
            val rx = lastRx
            if (rx != null && monoMs() - rx < cfg.livenessFreshMs) return true
            s
        }
        val alive = try {
            withTimeoutOrNull(timeoutMs) { probe() } == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        return lock.withLock {
            if (ws !== session || state != ConnState.CONNECTED) return@withLock false
            if (alive && session.isActive && !session.incoming.isClosedForReceive && !session.outgoing.isClosedForSend) {
                true
            } else {
                dropDeadSessionLocked(session, "liveness check failed")
                false
            }
        }
    }

    private fun dropDeadSessionLocked(session: DefaultClientWebSocketSession, reason: String) {
        if (ws === session) {
            ws = null
            imeOpen = false
            scope.launch { try { session.close() } catch (_: Throwable) {} }
            if (!closing) {
                setState(ConnState.DEGRADED, reason)
                startReconnectLocked()
            }
        }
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
        } catch (_: Exception) {
            // reader error: treated as a drop below
        }
        withContext(NonCancellable) {
            lock.withLock {
                if (ws === session) {
                    ws = null
                    imeOpen = false
                    if (!closing) {
                        setState(ConnState.DEGRADED, "connection dropped")
                        startReconnectLocked()
                    }
                }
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

    private fun startReconnectLocked() {
        if (!cfg.autoReconnect || closing || autoConnectBlocked || !hasCredentials() || silentAttempts >= silentLimitLocked()) return
        if (reconnector?.isActive == true) return
        reconnector = scope.launch { reconnectLoop() }
    }

    private suspend fun reconnectLoop() {
        // A TV that is still booting (2020 TU7000 after a cold boot) opens the socket and says nothing,
        // which looks like an Allow prompt that timed out. With a stored token that is not a refusal:
        // try again up to silentLimitLocked() times (never opening a socket without credentials).
        suspend fun keepTrying(e: PairingException): Boolean = lock.withLock {
            !closing && !autoConnectBlocked && hasCredentials() &&
                e.detail == ALLOW_TIMED_OUT && e.state !in BLOCKED_AUTO_STATES && silentAttempts < silentLimitLocked()
        }
        var sawOffline = false
        for (d in cfg.reconnectBackoffMs) {
            delay(d)
            if (closing || connected) return
            if (sawOffline && probe()) {
                noteFreshBootEvidenceNow()
                sawOffline = false
            }
            try {
                connect(allowPairing = false)
                return
            } catch (e: PairingException) {
                if (!keepTrying(e)) return
            } catch (_: TvUnreachable) {
                if (!sawOffline && !probe()) sawOffline = true
                continue
            }
        }
        lock.withLock {
            if (!closing && !connected && state !in BLOCKED_AUTO_STATES) {
                setState(ConnState.UNREACHABLE, "asleep or off network")
            }
        }
        while (!closing && cfg.autoReconnect) {
            delay(cfg.sleepPollMs)
            if (connected) return
            if (lock.withLock { autoConnectBlocked || !hasCredentials() || silentAttempts >= silentLimitLocked() }) return
            if (probe()) {
                if (sawOffline) {
                    noteFreshBootEvidenceNow()
                    sawOffline = false
                }
                try {
                    connect(allowPairing = false)
                    return
                } catch (e: PairingException) {
                    if (!keepTrying(e)) return
                } catch (_: TvUnreachable) {
                    continue
                }
            } else {
                sawOffline = true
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
            withContext(NonCancellable) {
                lock.withLock {
                    if (ws === s) {
                        ws = null
                        imeOpen = false
                        if (!closing) {
                            setState(ConnState.DEGRADED, "write failed")
                            startReconnectLocked()
                        }
                    }
                }
            }
            try { s.close() } catch (_: Throwable) {}
            throw NotConnected("write failed: ${e::class.simpleName ?: "error"}")
        }
    }

    suspend fun close() {
        val jobs = mutableListOf<Job>()
        var activeConnecting: DefaultClientWebSocketSession? = null
        var activeWs: DefaultClientWebSocketSession? = null
        lock.withLock {
            closing = true
            reconnector?.let { jobs += it }
            inFlight?.let { f ->
                f.cancelling = true
                f.job?.let { jobs += it }
                f.deferred.complete(Result.failure(TvUnreachable("channel closed")))
            }
            inFlight = null
            reader?.let { jobs += it }
            activeConnecting = connectingSession
            connectingSession = null
            activeWs = ws
            ws = null
        }
        activeConnecting?.let { try { it.close() } catch (_: Throwable) {} }
        activeWs?.let { try { it.close() } catch (_: Throwable) {} }
        for (j in jobs) if (j.isActive) j.cancelAndJoin()
        lock.withLock { setState(ConnState.CLOSED) }
    }

    /** Close the socket as if the network dropped (tests). */
    suspend fun dropForTest() {
        ws?.let { try { it.close() } catch (_: Throwable) {} }
    }
}

private val BLOCKED_AUTO_STATES = setOf(ConnState.DENIED, ConnState.UNAUTHORIZED, ConnState.CERT_MISMATCH)
private val RECOVERABLE_UNPAIRED_STATES = setOf(
    ConnState.IDLE, ConnState.DEGRADED, ConnState.UNREACHABLE, ConnState.CLOSED,
)

/** ms.remote.imeDone this soon after our SendInputString means the TV took the text and closed the field. */
internal const val TEXT_COMMIT_WINDOW_MS = 2000L

/** The detail of the [PairingException] thrown when the TV said nothing for [TvConfig.allowTimeoutMs]. */
internal const val ALLOW_TIMED_OUT = "allow prompt timed out"

/** Reconnects give up after this many silent sockets in a row with a stored token (each takes
 *  [TvConfig.allowTimeoutMs]; a cold-booting TU7000 was silent for under 35 s). */
internal const val SILENT_CONNECT_LIMIT = 4
