package app.remotetv.shared.ai

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * A home GPU machine on loopback for JVM tests: the AI manager (`POST /wake`, `GET /status`, the
 * contract of deploy/spark/rtv-ai-manager.py) and the model server (`POST /v1/chat/completions`).
 * `state` is what the manager reports; a /wake moves "off" to "starting", and `readyAfterWakes`
 * wakes/statuses later it reports "ready".
 */
class FakeAiServer : AutoCloseable {
    @Volatile var state = "off"
    @Volatile var readyAfterCalls = 2
    @Volatile var chatReply = """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[""" +
        """{"id":"c1","type":"function","function":{"name":"set_volume","arguments":"{\"level\": 20}"}}]}}]}"""
    @Volatile var chatStatus = 200
    @Volatile var chatDelayMs = 0L
    val calls = CopyOnWriteArrayList<String>()          // "POST /wake", "GET /status", ...
    val chatBodies = CopyOnWriteArrayList<String>()
    private var sinceWake = 0

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = ex.requestBody.readBytes().decodeToString()
            calls += "${ex.requestMethod} $path"
            val (code, text) = when ("${ex.requestMethod} $path") {
                "POST /wake" -> {
                    synchronized(this@FakeAiServer) {
                        if (state == "off") { state = "starting"; sinceWake = 0 }
                        tick()
                    }
                    200 to view()
                }
                "GET /status" -> { synchronized(this@FakeAiServer) { tick() }; 200 to view() }
                "POST /v1/chat/completions" -> {
                    chatBodies += body
                    if (chatDelayMs > 0) Thread.sleep(chatDelayMs)
                    chatStatus to chatReply
                }
                else -> 404 to "{}"
            }
            val bytes = text.encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private fun tick() {
        if (state == "starting" && ++sinceWake > readyAfterCalls) state = "ready"
    }

    private fun view() = """{"state": "$state", "since": 1796500000, "detail": "fake manager"}"""

    val url: String get() = "http://127.0.0.1:${server.address.port}"
    fun count(call: String) = calls.count { it == call }

    override fun close() = server.stop(0)
}
