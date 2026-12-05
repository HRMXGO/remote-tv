package app.remotetv.shared.ai

import app.remotetv.shared.LocalModel
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ModelUnavailable
import app.remotetv.shared.Status
import app.remotetv.shared.TVState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** AI on demand: the AiWaker client, the planner's wake messages, and the contract with the real
 *  Spark manager (deploy/spark/rtv-ai-manager.py). Mirrors hub/tests/test_ai_wake.py. */
class AiWakeTest {
    private fun waker(timeoutMs: Long = 500, http: AiHttp) = AiWaker("http://ai.test:8090/", timeoutMs = timeoutMs, http = http)

    @Test fun wakeAndStatusAgainstAManager() = runBlocking<Unit> {
        FakeAiServer().use { srv ->
            val w = AiWaker(srv.url + "/")
            val seen = mutableListOf<String>()
            w.onChange = { seen += it }
            assertEquals("off", w.state)                     // until the manager first answers
            assertEquals("off", w.status())
            assertEquals("starting", w.wake())
            assertEquals("fake manager", w.detail)
            assertEquals(1796500000.0, w.since)
            assertEquals("ready", withTimeout(5000) { var s = w.status(); while (s != "ready") { delay(10); s = w.status() }; s })
            assertEquals(listOf("starting", "ready"), seen)   // only changes are reported
            assertEquals(listOf("GET /status", "POST /wake"), srv.calls.take(2))
            w.close()
        }
    }

    @Test fun anythingWrongIsUnreachableNeverAnException() = runBlocking<Unit> {
        val answers = listOf<suspend () -> Pair<Int, String>>(
            { 500 to """{"state":"ready"}""" },
            { 200 to "not json" },
            { 200 to """{"state":"sleeping"}""" },
            { 200 to """["ready"]""" },
            { throw java.net.ConnectException("Connection refused") },
            { delay(10_000); 200 to """{"state":"ready"}""" },   // timeout
        )
        for (a in answers) {
            val w = waker(http = { _, _ -> a() })
            assertEquals(AiWake.UNREACHABLE, w.wake())
            assertEquals(AiWake.UNREACHABLE, w.state)
        }
        val w = waker(http = { _, _ -> 200 to """{"state":"ready","since":"x","detail":7}""" })
        assertEquals("ready", w.wake())                       // odd optional fields are tolerated
        assertEquals("", w.detail)
        assertEquals(null, w.since)
    }

    @Test fun cancellationIsNotSwallowed() = runBlocking<Unit> {
        val w = waker(timeoutMs = 60_000, http = { _, _ -> awaitCancellation() })
        val job = async { w.wake() }
        delay(50)
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
    }

    // ---- planner -------------------------------------------------------------------------------
    private object Down : LocalModel {
        override val name = "power"
        override suspend fun isAvailable() = true
        override suspend fun complete(request: ModelRequest): ModelReply = throw ModelUnavailable("connection refused")
    }

    private object Prose : LocalModel {
        override val name = "power"
        override suspend fun isAvailable() = true
        override suspend fun complete(request: ModelRequest) = ModelReply(text = "Sure, I can help with that!")
    }

    @Test fun noModelRepliedWakesAndSaysWhatIsHappening() = runBlocking<Unit> {
        for ((state, msg) in AiWake.MESSAGES) {
            val calls = mutableListOf<String>()
            val w = waker(http = { m, u -> calls += "$m $u"; if (state == AiWake.UNREACHABLE) throw java.io.IOException("down") else 200 to """{"state":"$state"}""" })
            val r = LocalPlanner(listOf(Down), waker = w).planDetailed("dim the lights and find a comedy", TVState(power = "on"), emptyList())
            assertEquals(Status.FAILED, r.status)
            assertEquals(msg, r.message)
            assertEquals(listOf("POST http://ai.test:8090/wake"), calls)
        }
        // without [ai.wake] (no waker) it is the plain "AI isn't answering" message
        val r = LocalPlanner(listOf(Down)).planDetailed("dim the lights", TVState(power = "on"), emptyList())
        assertEquals(UNREACHABLE_MESSAGE, r.message)
    }

    @Test fun aModelThatRepliedBadlyIsNotAWakeCase() = runBlocking<Unit> {
        val calls = mutableListOf<String>()
        val w = waker(http = { m, _ -> calls += m; 200 to """{"state":"ready"}""" })
        val r = LocalPlanner(listOf(Prose), waker = w).planDetailed("dim the lights", TVState(power = "on"), emptyList())
        assertEquals(FAIL_MESSAGE, r.message)
        assertEquals(emptyList(), calls)
    }

    @Test fun noTimeLeftMeansNoWakeCall() = runBlocking<Unit> {
        val slow = object : LocalModel {
            override val name = "power"
            override suspend fun isAvailable() = true
            override suspend fun complete(request: ModelRequest): ModelReply { delay(10_000); error("unreachable") }
        }
        val calls = mutableListOf<String>()
        val w = waker(http = { m, _ -> calls += m; 200 to """{"state":"starting"}""" })
        val r = LocalPlanner(listOf(slow), deadlineMs = 300, waker = w).planDetailed("dim the lights", TVState(power = "on"), emptyList())
        assertEquals(UNREACHABLE_MESSAGE, r.message)
        assertEquals(emptyList(), calls)
    }

    // ---- parity with the hub -------------------------------------------------------------------
    @Test fun messagesMatchTheHub() {
        val out = python("import json, sys; sys.path.insert(0, '.'); from remotetv.ai import wake; " +
            "print(json.dumps({'messages': wake.MESSAGES, 'states': list(wake.STATES), 'unreachable': wake.UNREACHABLE}))")
        val o = Json.parseToJsonElement(out).jsonObject
        val py = o["messages"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
        assertEquals(py, AiWake.MESSAGES)
        assertEquals(o["states"]!!.jsonArray.map { it.jsonPrimitive.content }, AiWake.STATES)
        assertEquals(o["unreachable"]!!.jsonPrimitive.content, AiWake.UNREACHABLE)
    }

    /** The real manager script, with the hub tests' fake model server and fake docker. */
    @Test fun contractWithTheSparkManager() = runBlocking<Unit> {
        val repo = Oracle.repo
        val py = File(Oracle.hub, ".venv/bin/python").takeIf { it.exists() }?.path ?: "python3"
        val tmp = Files.createTempDirectory("rtv-ai").toFile()
        val port = freePort(); val modelPort = freePort()
        val proc = ProcessBuilder(py, "-I", File(repo, "deploy/spark/rtv-ai-manager.py").path,
            "--model-dir", File(tmp, "Inkling-2-Mini").path,
            "--serve-cmd", "$py ${File(repo, "hub/tests/_fake_vllm.py").path} --delay 0.3",
            "--host", "127.0.0.1", "--port", "$port", "--model-port", "$modelPort",
            "--docker", "$py ${File(repo, "hub/tests/_fake_docker.py").path} ${File(tmp, "docker").path}",
            "--poll-s", "0.05", "--term-timeout-s", "2")
            .redirectErrorStream(true).redirectOutput(File(tmp, "manager.log")).start()
        try {
            val w = AiWaker("http://127.0.0.1:$port", timeoutMs = 2000)
            withTimeout(10_000) { while (w.status() == AiWake.UNREACHABLE) delay(50) }
            assertEquals("off", w.state)
            assertEquals("starting", w.wake())
            withTimeout(15_000) { while (w.status() != "ready") delay(100) }
            assertTrue("loaded" in w.detail, w.detail)
            assertEquals("ready", w.wake())                    // idempotent
            // the power model reaches the (fake) model server the manager started
            val reply = OpenAiCompatModel("http://127.0.0.1:$modelPort/v1").complete(
                ModelRequest("system", "volume 20", ToolSchema.toolSpecs(), ToolSchema.toolsJson(), null, 5000))
            assertEquals("ok", reply.text)
            w.close()
        } finally {
            proc.destroy()                                     // SIGTERM: the manager unloads the model
            assertTrue(proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS), File(tmp, "manager.log").readText())
            tmp.deleteRecursively()
        }
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }
}

/** Runs a Python snippet in hub/ with the hub's venv; returns stdout. */
internal fun python(code: String, stdin: String? = null): String {
    val py = File(Oracle.hub, ".venv/bin/python").takeIf { it.exists() }?.path ?: "python3"
    val proc = ProcessBuilder(py, "-c", code).directory(Oracle.hub).start()
    if (stdin != null) proc.outputStream.use { it.write(stdin.toByteArray()) } else proc.outputStream.close()
    val out = proc.inputStream.bufferedReader().readText()
    val err = proc.errorStream.bufferedReader().readText()
    check(proc.waitFor() == 0) { "python failed: $err" }
    return out
}
