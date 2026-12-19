package app.remotetv.shared.tv

import app.remotetv.shared.MemoryStore
import app.remotetv.shared.Status
import app.remotetv.shared.str
import app.remotetv.shared.testutil.SimProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Focused regressions for Phase 1 RemoteChannel review fixes (loopback only). */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteChannelReviewFixesTest {
    private fun SimProcess.log(): List<JsonObject> =
        Json.parseToJsonElement(get("/_sim/log")).jsonArray.map { it.jsonObject }
    private fun SimProcess.opens(): Int = log().count { it["kind"].str == "client_open" }
    private fun SimProcess.prompts(): Int = log().count { it["kind"].str == "allow_prompt" }

    private class RawWsServer(
        private val onClient: (sendText: (String) -> Unit) -> Unit,
    ) : AutoCloseable {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val accepted = AtomicInteger(0)
        private val sockets = CopyOnWriteArrayList<java.net.Socket>()
        @Volatile private var running = true

        init {
            Thread {
                while (running) {
                    val sock = try { server.accept() } catch (_: Exception) { break }
                    sockets += sock
                    Thread {
                        try {
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                            reader.readLine() ?: return@Thread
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
                            out.write(
                                ("HTTP/1.1 101 Switching Protocols\r\n" +
                                    "Upgrade: websocket\r\n" +
                                    "Connection: Upgrade\r\n" +
                                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
                            )
                            out.flush()
                            accepted.incrementAndGet()
                            onClient { text ->
                                val payload = text.toByteArray()
                                synchronized(out) {
                                    out.write(0x81)
                                    if (payload.size < 126) out.write(payload.size)
                                    else {
                                        out.write(126)
                                        out.write((payload.size shr 8) and 0xFF)
                                        out.write(payload.size and 0xFF)
                                    }
                                    out.write(payload)
                                    out.flush()
                                }
                            }
                            try { while (running && sock.getInputStream().read() != -1) {} } catch (_: Exception) {}
                        } catch (_: Exception) {
                        } finally {
                            runCatching { sock.close() }
                        }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }

        override fun close() {
            running = false
            runCatching { server.close() }
            sockets.forEach { runCatching { it.close() } }
        }
    }

    @Test fun preEntryCancellationCleansInFlightAndProtectsFutureJoiner() = runBlocking<Unit> {
        RawWsServer { sendText ->
            sendText("""{"event":"ms.channel.connect","data":{"id":"1"}}""")
        }.use { srv ->
            val serial = Dispatchers.Default.limitedParallelism(1)
            val scope = CoroutineScope(SupervisorJob() + serial)
            val http = createTvHttpClient { _, _ -> }
            val cfg = TvConfig(
                host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                savedConnectTimeoutMs = 2_000, autoReconnect = false,
            )
            val ch = RemoteChannel(cfg, TvTokens(MemoryStore(), cfg.host), { http }, { _, _ -> }, { true }, scope, { null }, {})
            val enteredBlocker = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            try {
                // Hold the serial dispatcher so flight #1 is queued but has not entered runConnectFlight yet.
                scope.launch {
                    enteredBlocker.countDown()
                    releaseBlocker.await(5, TimeUnit.SECONDS)
                }
                assertTrue(enteredBlocker.await(2, TimeUnit.SECONDS))

                val w1 = launch(Dispatchers.Default) { runCatching { ch.connect(allowPairing = false) } }
                delay(60)
                w1.cancel()
                w1.join()

                // Join while cancelled flight #1 has not finished cleanup yet; w2 must wait for cleanup and succeed.
                val w2 = async(Dispatchers.Default) { ch.connect(allowPairing = false) }
                delay(40)
                releaseBlocker.countDown()

                withTimeout(3_000) { w2.await() }
                assertTrue(ch.connected, "future joiner must connect cleanly after prior pre-entry cancellation")
                assertEquals(1, srv.accepted.get(), "cancelled pre-entry flight must not open a socket")
            } finally {
                releaseBlocker.countDown()
                ch.close()
                http.close()
                scope.cancel()
            }
        }
    }

    @Test fun cancelledSilentOpenedAttemptCountsAgainstRetryLimit() = runBlocking<Unit> {
        RawWsServer { /* stay silent */ }.use { srv ->
            val serial = Dispatchers.Default.limitedParallelism(1)
            val scope = CoroutineScope(SupervisorJob() + serial)
            val http = createTvHttpClient { _, _ -> }
            val cfg = TvConfig(
                host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                savedConnectTimeoutMs = 5_000, savedSilentLimit = 2,
                silentExhaustionDenied = false, autoReconnect = false,
            )
            val ch = RemoteChannel(cfg, TvTokens(MemoryStore(), cfg.host), { http }, { _, _ -> }, { true }, scope, { null }, {})
            try {
                // Already online (no fresh boot): 1 cancelled opened silent attempt pauses automatic retries.
                val j1 = launch(Dispatchers.Default) { runCatching { ch.connect(allowPairing = false) } }
                withTimeout(2_000) { while (srv.accepted.get() < 1) delay(20) }
                delay(80)
                j1.cancel()
                j1.join()
                withTimeout(2_000) { while (ch.state == ConnState.CONNECTING) delay(20) }
                assertEquals(ConnState.UNREACHABLE, ch.state)

                val blocked = assertFailsWith<PairingException> { ch.connect(allowPairing = false) }
                assertEquals(ConnState.UNREACHABLE, blocked.state)
                assertEquals(1, srv.accepted.get(), "cancelled silent attempt must prevent bypass via command timeout")

                // Fresh boot grants savedSilentLimit=2; 2 cancelled opened attempts exhaust it cleanly.
                ch.noteFreshBootEvidenceNow()
                repeat(2) { idx ->
                    val j = launch(Dispatchers.Default) { runCatching { ch.connect(allowPairing = false) } }
                    withTimeout(2_000) { while (srv.accepted.get() < 2 + idx) delay(20) }
                    delay(80)
                    j.cancel()
                    j.join()
                    withTimeout(2_000) { while (ch.state == ConnState.CONNECTING) delay(20) }
                }
                assertFailsWith<PairingException> { ch.connect(allowPairing = false) }
                assertEquals(3, srv.accepted.get(), "fresh-boot cancelled attempts must stop at savedSilentLimit=2")
            } finally {
                ch.close()
                http.close()
                scope.cancel()
            }
        }
    }

    @Test fun connectErrorsNeverLeakTokenUrlInExceptionOrStateDetail() = runBlocking<Unit> {
        val secret = "SECRET_TV_TOKEN_987654"
        val store = MemoryStore().apply { put("tv.token.127.0.0.1", secret) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val details = CopyOnWriteArrayList<String>()
        val cfg = TvConfig(host = "127.0.0.1", restPort = 1, wsPort = 2, tls = true, autoReconnect = false)
        val ch = RemoteChannel(
            cfg = cfg,
            tokens = TvTokens(store, cfg.host),
            http = { throw IllegalStateException("wss://127.0.0.1:8002/api/v2/channels/samsung.remote.control?token=$secret") },
            emit = { ev, d -> if (ev == "conn_state") details += (d["detail"].str ?: "") },
            probe = { false },
            scope = scope,
            peerCert = { null },
            resetPeerCert = {},
        )
        try {
            val err = assertFailsWith<TvUnreachable> { ch.connect(allowPairing = false) }
            assertFalse(secret in (err.message ?: ""), "exception leaked token: ${err.message}")
            assertFalse("token=" in (err.message ?: ""), "exception leaked token URL: ${err.message}")
            assertTrue(details.none { secret in it || "token=" in it }, "conn_state detail leaked token: $details")
        } finally {
            ch.close()
            scope.cancel()
        }
    }

    @Test fun missingCredentialAutoConnectDoesNotStompInProgressExplicitPairing() = runBlocking<Unit> {
        SimProcess.start(listOf("--pairing", "manual")).use { sim ->
            val store = MemoryStore()
            val tv = SamsungTv(
                TvConfig.forSim(sim.portBase).copy(promptDetectMs = 200, allowTimeoutMs = 5_000, autoReconnect = false),
                store,
            )
            val states = CopyOnWriteArrayList<String>()
            tv.addListener { ev, d -> if (ev == "conn_state") states += d["state"].str!! }
            try {
                val pairJob = async { tv.pair() }
                withTimeout(3_000) {
                    while (tv.connectionState != ConnState.CONNECTING && tv.connectionState != ConnState.AWAITING_ALLOW) {
                        delay(15)
                    }
                }
                assertFalse(tv.connectSaved())
                withTimeout(3_000) { while (tv.connectionState != ConnState.AWAITING_ALLOW) delay(20) }
                assertFalse(tv.connectSaved())
                assertEquals(ConnState.AWAITING_ALLOW, tv.connectionState)
                assertFalse(ConnState.NEEDS_PAIRING in states, "auto-connect stomped explicit pairing: $states")

                sim.post("/_sim/allow")
                assertEquals(ConnState.CONNECTED, pairJob.await())
            } finally {
                tv.close()
            }
        }
    }

    @Test fun restProbeDoesNotRefreshLastRxAndFailedProbeDropTriggersReconnect() = runBlocking<Unit> {
        RawWsServer { sendText ->
            sendText("""{"event":"ms.channel.connect","data":{"id":"1"}}""")
        }.use { srv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
            val http = createTvHttpClient { _, _ -> }
            val probeAlive = AtomicBoolean(true)
            val probeCalls = AtomicInteger(0)
            val cfg = TvConfig(
                host = "127.0.0.1", restPort = 1, wsPort = srv.port, tls = false,
                livenessFreshMs = 40, reconnectBackoffMs = listOf(40, 80), sleepPollMs = 60, autoReconnect = true,
            )
            val ch = RemoteChannel(
                cfg, TvTokens(MemoryStore(), cfg.host), { http }, { _, _ -> },
                probe = { probeCalls.incrementAndGet(); probeAlive.get() },
                scope = scope, peerCert = { null }, resetPeerCert = {},
            )
            try {
                ch.connect(allowPairing = false)
                assertTrue(ch.connected)
                val rxBeforeProbe = ch.lastRx
                assertNotNull(rxBeforeProbe)

                delay(70)
                assertTrue(ch.checkLiveness(300))
                assertEquals(1, probeCalls.get())
                assertEquals(rxBeforeProbe, ch.lastRx, "REST probe must not refresh WS lastRx")

                assertTrue(ch.checkLiveness(300))
                assertEquals(2, probeCalls.get(), "second stale check must still probe since lastRx was not refreshed")

                probeAlive.set(false)
                assertFalse(ch.checkLiveness(300))
                assertEquals(ConnState.DEGRADED, ch.state)

                probeAlive.set(true)
                withTimeout(3_000) { while (!ch.connected) delay(25) }
                assertTrue(srv.accepted.get() >= 2, "failed probe drop must trigger reconnect")
            } finally {
                ch.close()
                http.close()
                scope.cancel()
            }
        }
    }

    @Test fun androidOnlineSilencePausesAfterOneAttemptAndRealBootRecovers() = runBlocking<Unit> {
        SimProcess.start(listOf("--pairing", "auto", "--allow-delay", "0.05")).use { sim ->
            val store = MemoryStore()
            val cfg = TvConfig.forSim(sim.portBase).copy(
                savedConnectTimeoutMs = 200,
                allowTimeoutMs = 5_000,
                savedSilentLimit = 3,
                silentExhaustionDenied = false,
                reconnectBackoffMs = listOf(40, 40),
                sleepPollMs = 80,
            )
            val setup = SamsungTv(cfg, store)
            setup.connect()
            setup.close()
            val savedToken = store.get("tv.token.127.0.0.1")
            assertNotNull(savedToken)

            sim.post("/_sim/faults", """{"silent_connects":10}""")
            sim.post("/_sim/log/clear")

            val tv = SamsungTv(cfg, store)
            val states = CopyOnWriteArrayList<String>()
            tv.addListener { ev, d -> if (ev == "conn_state") states += d["state"].str!! }
            try {
                // 1. TV already online: pause after 1 silent saved handshake (no repeated Allow prompts).
                assertFalse(tv.connectSaved())
                assertEquals(1, sim.opens())
                assertEquals(ConnState.UNREACHABLE, tv.connectionState)
                assertFalse(tv.connectSaved())
                assertEquals(Status.FAILED, tv.sendKey("KEY_HOME").status)
                assertEquals(1, sim.opens(), "online silence must pause after 1 attempt")
                assertEquals(savedToken, store.get("tv.token.127.0.0.1"))
                assertFalse(ConnState.AWAITING_ALLOW in states)
                assertFalse(ConnState.DENIED in states)

                // 2. Real boot (standby -> on) with 2 silent boot connects recovers on attempt 3.
                sim.post("/_sim/power", """{"state":"standby"}""")
                delay(150)
                assertEquals("standby", tv.getState().power)
                sim.post("/_sim/faults", """{"silent_connects":2}""")
                sim.post("/_sim/power", """{"state":"on"}""")
                delay(150)
                assertEquals("on", tv.getState().power)
                assertFalse(tv.connectSaved())
                assertFalse(tv.connectSaved())
                assertTrue(tv.connectSaved(), "real boot must recover after bounded silent attempts")
                assertEquals(ConnState.CONNECTED, tv.connectionState)
                assertEquals(0, sim.prompts())

                // 3. Connected drop while TV stays online pauses reconnectLoop after 1 silent attempt.
                sim.post("/_sim/faults", """{"silent_connects":10}""")
                sim.post("/_sim/log/clear")
                tv.dropForTest()
                withTimeout(3_000) {
                    while (!(sim.opens() >= 1 && tv.connectionState == ConnState.UNREACHABLE)) delay(25)
                }
                delay(300)
                assertEquals(1, sim.opens(), "online drop reconnect must pause after 1 silent attempt")
                assertEquals(ConnState.UNREACHABLE, tv.connectionState)

                // 4. Explicit pairing recovers out of paused state; real reboot via reconnectLoop also recovers.
                sim.post("/_sim/faults", """{"silent_connects":0}""")
                assertEquals(ConnState.CONNECTED, tv.pair())
                sim.post("/_sim/power", """{"state":"standby"}""")
                withTimeout(2_000) { while (tv.connectionState != ConnState.UNREACHABLE) delay(25) }
                delay(120)
                sim.post("/_sim/faults", """{"silent_connects":2}""")
                sim.post("/_sim/power", """{"state":"on"}""")
                withTimeout(4_000) { while (tv.connectionState != ConnState.CONNECTED) delay(30) }
                assertEquals(ConnState.CONNECTED, tv.connectionState)
            } finally {
                tv.close()
            }
        }
    }
}
