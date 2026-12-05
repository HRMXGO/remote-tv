package app.remotetv.shared.tv

import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The real 2020 Samsung (UN65TU700DFXZA) answers REST :8001 with HTTP/1.1 and no `Connection` header,
 * then closes the socket. A pooling client (OkHttp, retry off) reused the dead socket, so every
 * other request failed at once: the state poll flipped between "on" and "standby", launches fell
 * back to the WebSocket and launch checks stopped early. This server behaves like that TV.
 */
class RestKeepAliveTest {
    private val server = ServerSocket(0)
    private val served = AtomicInteger()
    /** How long the server waits before answering a POST (the real TV: ~4.3 s for a launch). */
    @Volatile private var postDelayMs = 0L
    private val http = createTvHttpClient { _, _ -> }

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (e: Exception) { break }
                s.use { sock ->
                    val input = sock.getInputStream().bufferedReader()
                    var line = input.readLine() ?: return@use
                    val method = line.substringBefore(' ')
                    var length = 0
                    while (true) {
                        line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) length = line.substringAfter(':').trim().toInt()
                    }
                    repeat(length) { input.read() }
                    if (method == "POST" && postDelayMs > 0) Thread.sleep(postDelayMs)
                    val body = if (method == "GET") """{"device":{"PowerState":"on","name":"[TV] Test"}}""" else "{}"
                    val bytes = body.toByteArray()
                    // No "Connection: close", and the socket closes right after the response (the TV's behavior).
                    sock.getOutputStream().write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n\r\n").toByteArray() + bytes)
                    sock.getOutputStream().flush()
                    served.incrementAndGet()
                }
            }
        }
    }

    @AfterTest
    fun tearDown() {
        server.close()
        http.close()
    }

    private val cfg = TvConfig(host = "127.0.0.1", restPort = server.localPort)

    @Test
    fun consecutiveRequestsSurviveTheTvClosingEachConnection() = runBlocking {
        val rest = TvRest(cfg) { http }
        repeat(6) { i ->
            val info = rest.deviceInfo(1500)
            assertEquals("on", (info["device"] as kotlinx.serialization.json.JsonObject)["PowerState"].toString().trim('"'),
                "request ${i + 1}")
            Thread.sleep(100)
        }
        rest.launch("111299001912")       // POST on the same client: must reach the TV, not fail on a dead socket
        assertEquals(7, served.get())
    }

    @Test
    fun launchWaitsLongerThanOtherRestCalls() = runBlocking {
        assertEquals(6000, TvConfig(host = "x").launchTimeoutMs)
        // Scaled down: other REST calls give up after 300 ms, a launch after 1.5 s; the TV answers in 700 ms.
        postDelayMs = 700
        val rest = TvRest(cfg.copy(restTimeoutMs = 300, launchTimeoutMs = 1500)) { http }
        rest.launch("111299001912")       // used to throw TvUnreachable ("timeout") and fall back to the WebSocket
        val tooShort = TvRest(cfg.copy(restTimeoutMs = 300, launchTimeoutMs = 300)) { http }
        assertFailsWith<TvUnreachable> { tooShort.launch("111299001912") }
        Unit
    }
}
