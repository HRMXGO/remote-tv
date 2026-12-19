package app.remotetv.shared.tv

import app.remotetv.shared.BrainConfig
import app.remotetv.shared.KeyValueStore
import app.remotetv.shared.LinkState
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.Status
import app.remotetv.shared.bool
import app.remotetv.shared.int
import app.remotetv.shared.monoMs
import app.remotetv.shared.str
import app.remotetv.shared.testutil.SimProcess
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Phase 1 proofs: saved-session authentication, under-lock credential checks, silent vs refusal
 * handling, delayed handshake, concurrent in-flight sharing, cancellation/close cleanup, and
 * half-open/dropped liveness.
 */
class SavedSessionAuthTest {
    private fun SimProcess.state(): JsonObject = Json.parseToJsonElement(get("/_sim/state")).jsonObject
    private fun SimProcess.log(): List<JsonObject> = Json.parseToJsonElement(get("/_sim/log")).jsonArray.map { it.jsonObject }
    private fun SimProcess.prompts(): Int = log().count { it["kind"].str == "allow_prompt" }
    private fun SimProcess.opens(): Int = log().count { it["kind"].str == "client_open" }

    /** Minimal raw loopback plain-WS test server for deterministic handshake timing, late refusal,
     *  and half-open ping-timeout tests (never touches real devices or broadcasts). */
    private class RawWsServer(
        private val onClient: (sendText: (String) -> Unit, closeNow: () -> Unit, reqLine: String) -> Unit,
    ) : AutoCloseable {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val accepted = AtomicInteger(0)
        private val sockets = CopyOnWriteArrayList<java.net.Socket>()
        @Volatile private var running = true

        private val thread = Thread {
            while (running) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                sockets += sock
                Thread {
                    try {
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val reqLine = reader.readLine() ?: return@Thread
                        var wsKey: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                                wsKey = line.substringAfter(':').trim()
                            }
                        }
                        if (wsKey == null) { sock.close(); return@Thread }
                        val accept = Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1")
                                .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                        )
                        val out = sock.getOutputStream()
                        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $accept\r\n\r\n"
                        out.write(resp.toByteArray())
                        out.flush()
                        accepted.incrementAndGet()
                        onClient(
                            { text ->
                                val payload = text.toByteArray()
                                synchronized(out) {
                                    out.write(0x81)
                                    when {
                                        payload.size < 126 -> out.write(payload.size)
                                        payload.size < 65536 -> {
                                            out.write(126)
                                            out.write((payload.size shr 8) and 0xFF)
                                            out.write(payload.size and 0xFF)
                                        }
                                        else -> error("payload too large")
                                    }
                                    out.write(payload)
                                    out.flush()
                                }
                            },
                            { runCatching { sock.close() } },
                            reqLine,
                        )
                        // Keep socket open until closed by peer or server teardown.
                        try { while (running && sock.getInputStream().read() != -1) {} } catch (_: Exception) {}
                    } catch (_: Exception) {
                    } finally {
                        runCatching { sock.close() }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running = false
            runCatching { server.close() }
            sockets.forEach { runCatching { it.close() } }
        }
    }

    @Test fun noTokenStartSavedNeverOpensSocketOrPrompts() = runBlocking<Unit> {
        SimProcess.start(listOf("--pairing", "manual")).use { sim ->
            val store = MemoryStore()
            val cfg = BrainConfig(
                tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
                tvUpnpPort = sim.portBase + 197, statePollMs = 100,
            )
            val b = RemoteBrain(cfg, store, emptyList())
            try {
                b.startSaved()
                withTimeout(3000) { while (b.state.value.tv != LinkState.NEEDS_PAIRING) delay(20) }
                delay(250)
                b.resumeSaved()
                val k = b.key("home")
                assertEquals(Status.FAILED, k.status)
                assertEquals(0, sim.opens(), "saved-only start without token must never open a socket")
                assertEquals(0, sim.prompts(), "no Allow prompt may be raised")
                assertEquals(0, sim.state()["pending_prompts"].int)
            } finally {
                b.stop()
            }
        }
    }

    @Test fun validSavedTokenConnectsFastWithoutPromptAndReusesHealthySession() = runBlocking<Unit> {
        SimProcess.start(listOf("--pairing", "auto", "--allow-delay", "0.05")).use { sim ->
            val store = MemoryStore()
            val cfg = BrainConfig(
                tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
                tvUpnpPort = sim.portBase + 197, keyIntervalMs = 20,
            )
            // First explicit pairing stores token in store.
            val pairBrain = RemoteBrain(cfg, store, emptyList())
            try {
                assertTrue(pairBrain.pairTv().ok)
                assertNotNull(store.get("tv.token.127.0.0.1"))
            } finally {
                pairBrain.stop()
            }
            sim.post("/_sim/log/clear")

            // Cold start with saved store: must authenticate quickly with zero prompts.
            val timings = CopyOnWriteArrayList<Triple<String, Long, String>>()
            val b = RemoteBrain(cfg, store, emptyList()).also {
                it.timingLog = { ev, ms, d -> timings += Triple(ev, ms, d) }
            }
            try {
                val t0 = monoMs()
                b.startSaved()
                withTimeout(3000) { while (b.state.value.tv != LinkState.CONNECTED) delay(10) }
                val authMs = monoMs() - t0
                assertTrue(authMs < 1500, "saved start took $authMs ms")
                assertEquals(0, sim.prompts(), "saved token must not prompt")
                assertEquals(1, sim.opens(), "exactly one WS open")

                // Foreground resume reuses healthy session without opening a second socket.
                val reuseT0 = monoMs()
                b.resumeSaved()
                val reuseMs = monoMs() - reuseT0
                assertTrue(reuseMs < 200, "healthy reuse took $reuseMs ms")
                assertEquals(LinkState.CONNECTED, b.state.value.tv)
                assertEquals(1, sim.opens(), "healthy reuse must not open a second WS")
                assertTrue(timings.any { it.first == "authenticated" }, "timings=$timings")
                assertTrue(timings.any { it.first == "reused_session" }, "timings=$timings")
            } finally {
                b.stop()
            }

            // Verify minimal Keystore IPC during saved-token cold auth: 1 token read, 1 cert read, 0 unchanged rewrites.
            val tokenReads = AtomicInteger(0)
            val tokenWrites = AtomicInteger(0)
            val certReads = AtomicInteger(0)
            val certWrites = AtomicInteger(0)
            val countedStore = object : KeyValueStore {
                override fun get(key: String): String? {
                    if (key.startsWith("tv.token.")) tokenReads.incrementAndGet()
                    if (key.startsWith("tv.cert.")) certReads.incrementAndGet()
                    return store.get(key)
                }
                override fun put(key: String, value: String?) {
                    if (key.startsWith("tv.token.")) tokenWrites.incrementAndGet()
                    if (key.startsWith("tv.cert.")) certWrites.incrementAndGet()
                    store.put(key, value)
                }
            }
            val b2 = RemoteBrain(cfg.copy(statePollMs = 60_000), countedStore, emptyList())
            try {
                b2.startSaved()
                withTimeout(3000) { while (b2.state.value.tv != LinkState.CONNECTED) delay(10) }
                assertEquals(1, tokenReads.get(), "saved cold auth must read tv.token once under lock")
                assertEquals(0, tokenWrites.get(), "unchanged token must not be rewritten")
                assertEquals(1, certReads.get(), "saved cold auth must read tv.cert once")
                assertEquals(0, certWrites.get(), "unchanged cert pin must not be rewritten")
            } finally {
                b2.stop()
            }
        }
    }

    @Test fun revokedTokenClearsCredentialsAndStopsAllAutomaticRetries() = runBlocking<Unit> {
        SimProcess.start(listOf("--pairing", "auto", "--allow-delay", "0.05")).use { sim ->
            val store = MemoryStore()
            val tvCfg = TvConfig.forSim(sim.portBase).copy(
                savedConnectTimeoutMs = 400, savedSilentLimit = 2, silentExhaustionDenied = false,
            )
            val setup = SamsungTv(tvCfg, store)
            setup.connect()
            setup.close()
            assertNotNull(store.get("tv.token.127.0.0.1"))

            // Revoke token on TV and deny unauthorized clients.
            sim.post("/_sim/tokens/clear")
            sim.post("/_sim/pairing", """{"mode":"deny","allow_delay":0.05}""")
            sim.post("/_sim/log/clear")

            val b = RemoteBrain(
                BrainConfig(
                    tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
                    tvUpnpPort = sim.portBase + 197, statePollMs = 80,
                ),
                store, emptyList(), driver = SamsungTv(tvCfg, store),
            )
            try {
                b.startSaved()
                withTimeout(3000) { while (b.state.value.tv != LinkState.NEEDS_PAIRING) delay(20) }
                assertNull(store.get("tv.token.127.0.0.1"), "refused token must be cleared")
                val opensAfterRefusal = sim.opens()
                assertEquals(1, opensAfterRefusal)
                // Polling, foreground resume, fresh boot evidence, and key commands must NOT retry.
                delay(300)
                b.resumeSaved()
                assertEquals(Status.FAILED, b.key("home").status)
                delay(150)
                assertEquals(opensAfterRefusal, sim.opens(), "no retry loop after unauthorized")
            } finally {
                b.stop()
            }
        }
    }

    @Test fun silentSavedSessionPreservesTokenStaysOutOfPairingUiBoundsAttemptsAndRecoversOnFreshBoot() = runBlocking<Unit> {
        SimProcess.start(listOf("--pairing", "auto", "--allow-delay", "0.05")).use { sim ->
            val store = MemoryStore()
            val tvCfg = TvConfig.forSim(sim.portBase).copy(
                savedConnectTimeoutMs = 250,
                allowTimeoutMs = 10_000,
                savedSilentLimit = 2,
                silentExhaustionDenied = false,
                reconnectBackoffMs = listOf(50),
                sleepPollMs = 100,
            )
            val initTv = SamsungTv(tvCfg, store)
            initTv.connect()
            initTv.close()
            val savedToken = store.get("tv.token.127.0.0.1")
            assertNotNull(savedToken)

            // Make TV silently accept WS sockets without responding (indistinguishable from boot / silent Allow).
            sim.post("/_sim/faults", """{"silent_connects":10}""")
            sim.post("/_sim/log/clear")

            val tv = SamsungTv(tvCfg, store)
            val states = CopyOnWriteArrayList<String>()
            tv.addListener { ev, d -> if (ev == "conn_state") states += d["state"].str!! }
            val b = RemoteBrain(
                BrainConfig(
                    tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
                    tvUpnpPort = sim.portBase + 197, statePollMs = 80,
                ),
                store, emptyList(), driver = tv,
            )
            try {
                val t0 = monoMs()
                b.startSaved()
                withTimeout(3000) { while (sim.opens() < 1) delay(30) }
                // Separate saved-session deadline: finishes well before the 10 s allowTimeoutMs.
                assertTrue(monoMs() - t0 < 3000, "saved deadline must be separate from allowTimeoutMs")
                delay(350) // allow several poll cycles + resume + command
                b.resumeSaved()
                assertEquals(Status.FAILED, b.key("home").status)
                delay(150)

                assertEquals(1, sim.opens(), "online silent saved session must pause after 1 attempt")
                assertEquals(savedToken, store.get("tv.token.127.0.0.1"), "credentials must be preserved on silence")
                assertFalse(ConnState.AWAITING_ALLOW in states, "silent saved session must never enter AWAITING_ALLOW: $states")
                assertFalse(ConnState.NEEDS_PAIRING in states, "silent saved session must stay out of pairing UI: $states")
                assertFalse(ConnState.DENIED in states, "Android saved-only silence must stay UNREACHABLE, not DENIED: $states")
                assertEquals(LinkState.UNREACHABLE, b.state.value.tv)

                // Credible fresh boot evidence: TV goes to standby, boots with 1 silent socket, then connects.
                sim.post("/_sim/power", """{"state":"standby"}""")
                delay(180)
                sim.post("/_sim/faults", """{"silent_connects":1}""")
                sim.post("/_sim/power", """{"state":"on"}""")
                withTimeout(4000) { while (b.state.value.tv != LinkState.CONNECTED) delay(30) }
                assertEquals(LinkState.CONNECTED, b.state.value.tv)
                assertEquals(0, sim.prompts())
            } finally {
                b.stop()
            }
        }
    }

    @Test fun delayedHandshakeOnlyReadyAfterChannelConnectAndConcurrentCallersShareFlight() = runBlocking<Unit> {
        val server = RawWsServer { sendText, _, _ ->
            Thread.sleep(250)
            sendText("""{"event":"ms.channel.connect","data":{"id":"1"}}""")
        }
        server.use { srv ->
            val store = MemoryStore()
            val tv = SamsungTv(
                TvConfig(
                    host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                    savedConnectTimeoutMs = 2000, autoReconnect = false,
                ),
                store,
            )
            try {
                coroutineScope {
                    val c1 = async { tv.connectSaved() }
                    val c2 = async { tv.connectSaved() }
                    delay(80)
                    // Socket is open, but ms.channel.connect has NOT arrived yet: MUST NOT be CONNECTED.
                    assertTrue(tv.connectionState != ConnState.CONNECTED, "must wait for ms.channel.connect")
                    val results = awaitAll(c1, c2)
                    assertEquals(listOf(true, true), results)
                }
                assertEquals(ConnState.CONNECTED, tv.connectionState)
                assertEquals(1, srv.accepted.get(), "concurrent callers must share one WebSocket handshake")
            } finally {
                tv.close()
            }
        }
    }

    @Test fun lateRefusalAndCancellationAndCloseDuringHandshakeLeaveCleanState() = runBlocking<Unit> {
        // 1. Late refusal (ms.channel.unauthorized arriving after promptDetectMs during saved connect) stops retries.
        RawWsServer { sendText, _, _ ->
            Thread.sleep(220)
            sendText("""{"event":"ms.channel.unauthorized"}""")
        }.use { srv ->
            val store = MemoryStore()
            val tv = SamsungTv(
                TvConfig(
                    host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                    promptDetectMs = 80, savedConnectTimeoutMs = 1500, autoReconnect = false,
                ),
                store,
            )
            try {
                assertFalse(tv.connectSaved())
                assertEquals(ConnState.DENIED, tv.connectionState)
                val opens = srv.accepted.get()
                assertFalse(tv.connectSaved(), "must not retry after late refusal")
                assertEquals(opens, srv.accepted.get())
            } finally {
                tv.close()
            }
        }

        // 2. Cancelling sole caller during handshake clears transitional state (never stuck CONNECTING/AWAITING_ALLOW).
        RawWsServer { _, _, _ -> /* stay silent */ }.use { srv ->
            val tv = SamsungTv(
                TvConfig(
                    host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                    promptDetectMs = 80, allowTimeoutMs = 5000, savedConnectTimeoutMs = 5000, autoReconnect = false,
                ),
                MemoryStore(),
            )
            try {
                val job = launch { tv.connectSaved() }
                withTimeout(2000) { while (srv.accepted.get() < 1) delay(20) }
                delay(50)
                job.cancel()
                job.join()
                withTimeout(2000) {
                    while (tv.connectionState == ConnState.CONNECTING || tv.connectionState == ConnState.AWAITING_ALLOW) {
                        delay(20)
                    }
                }
                assertEquals(ConnState.UNREACHABLE, tv.connectionState)
            } finally {
                tv.close()
            }
        }

        // 3. close() during in-flight handshake aborts cleanly and lands in CLOSED.
        RawWsServer { _, _, _ -> /* stay silent */ }.use { srv ->
            val tv = SamsungTv(
                TvConfig(
                    host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                    savedConnectTimeoutMs = 5000, autoReconnect = false,
                ),
                MemoryStore(),
            )
            val job = launch { runCatching { tv.connectSaved() } }
            withTimeout(2000) { while (srv.accepted.get() < 1) delay(20) }
            tv.close()
            job.join()
            assertEquals(ConnState.CLOSED, tv.connectionState)
        }
    }

    @Test fun enforcedCertMismatchStopsAutomaticRetriesUntilAccepted() = runBlocking<Unit> {
        SimProcess.start(listOf("--pairing", "auto", "--allow-delay", "0.05")).use { sim ->
            val store = MemoryStore()
            val cfg = TvConfig.forSim(sim.portBase).copy(pinPolicy = "enforce", autoReconnect = false)
            val setup = SamsungTv(cfg, store)
            setup.connect()
            setup.close()

            // Corrupt pinned cert to simulate enforced mismatch.
            store.put("tv.cert.127.0.0.1", "00".repeat(32))
            sim.post("/_sim/log/clear")

            val tv = SamsungTv(cfg, store)
            try {
                assertFalse(tv.connectSaved())
                assertEquals(ConnState.CERT_MISMATCH, tv.connectionState)
                val opens = sim.opens()
                assertEquals(1, opens)
                // Automatic retries remain blocked until explicit acceptNewCert().
                assertFalse(tv.connectSaved())
                assertEquals(opens, sim.opens(), "enforced cert mismatch must block automatic retries")

                tv.acceptNewCert()
                assertTrue(tv.connectSaved())
                assertEquals(ConnState.CONNECTED, tv.connectionState)
            } finally {
                tv.close()
            }
        }
    }

    @Test fun droppedAndHalfOpenSessionsMoveOfflineImmediately() = runBlocking<Unit> {
        // 1. Live drop emits DEGRADED -> LinkState.UNREACHABLE immediately (never stays CONNECTED).
        SimProcess.start(listOf("--pairing", "auto", "--allow-delay", "0.05")).use { sim ->
            val store = MemoryStore()
            val tvCfg = TvConfig.forSim(sim.portBase).copy(autoReconnect = false)
            val tv = SamsungTv(tvCfg, store)
            val b = RemoteBrain(
                BrainConfig(tvHost = "127.0.0.1", statePollMs = 60_000),
                store, emptyList(), driver = tv,
            )
            try {
                assertTrue(b.pairTv().ok)
                assertEquals(LinkState.CONNECTED, b.state.value.tv)
                tv.dropForTest()
                withTimeout(2000) { while (b.state.value.tv == LinkState.CONNECTED) delay(20) }
                assertEquals(ConnState.DEGRADED, tv.connectionState)
                assertEquals(LinkState.UNREACHABLE, b.state.value.tv, "DEGRADED must map to offline, never CONNECTED")
            } finally {
                b.stop()
            }
        }

        // 2. Half-open socket (server accepts connect, never replies to WS ping): OkHttp pingInterval detects drop.
        RawWsServer { sendText, _, _ ->
            sendText("""{"event":"ms.channel.connect","data":{"id":"1"}}""")
            // Never reads/responds to ping frames; OkHttp pingInterval triggers timeout drop.
        }.use { srv ->
            val tv = SamsungTv(
                TvConfig(
                    host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                    keepaliveMs = 250, livenessFreshMs = 50, autoReconnect = false,
                ),
                MemoryStore(),
            )
            try {
                assertTrue(tv.connectSaved())
                assertEquals(ConnState.CONNECTED, tv.connectionState)
                // Bounded liveness check after idle window detects unreachable half-open peer immediately.
                delay(80)
                assertFalse(tv.checkLiveness(timeoutMs = 300))
                assertEquals(ConnState.DEGRADED, tv.connectionState)
            } finally {
                tv.close()
            }
        }
    }
}
