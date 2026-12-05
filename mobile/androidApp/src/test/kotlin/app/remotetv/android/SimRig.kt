package app.remotetv.android

import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * The Python Samsung simulator (`hub/.venv/bin/python -m sim`) as a child process, on its own free
 * ports (29000-29900, away from the shared-core tests). Never touches a real TV.
 */
class SimRig private constructor(val portBase: Int, private val proc: Process, val log: File) : AutoCloseable {
    fun get(path: String): String = http("GET", path, null)
    fun post(path: String, json: String = "{}"): String = http("POST", path, json)

    private fun http(method: String, path: String, body: String?): String {
        val c = URI("http://127.0.0.1:$portBase$path").toURL().openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 2000; c.readTimeout = 5000
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        return try { c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }

    override fun close() {
        proc.destroy()
        if (!proc.waitFor(3, TimeUnit.SECONDS)) proc.destroyForcibly()
    }

    companion object {
        fun repoRoot(): File? {
            System.getenv("REMOTETV_REPO")?.let { if (File(it, "hub/.venv").exists()) return File(it) }
            var d: File? = File("").absoluteFile
            while (d != null && !File(d, "hub/.venv").exists()) d = d.parentFile
            return d
        }

        fun available(): Boolean = repoRoot()?.let { File(it, "hub/.venv/bin/python").exists() } == true

        private fun free(p: Int) = try { ServerSocket(p).use { true } } catch (_: Exception) { false }

        fun start(extra: List<String> = emptyList()): SimRig {
            val root = repoRoot() ?: error("repo root with hub/.venv not found")
            val base = (29000..29900 step 10).shuffled().first { b -> listOf(0, 1, 2, 9, 197).all { free(b + it) } }
            val log = File.createTempFile("android-sim-$base-", ".log")
            val proc = ProcessBuilder(listOf(File(root, "hub/.venv/bin/python").path, "-m", "sim", "--port-base", "$base") + extra)
                .directory(root).redirectErrorStream(true).redirectOutput(log).start()
            val rig = SimRig(base, proc, log)
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) error("sim exited: ${log.readText()}")
                try { rig.get("/_sim/state"); return rig } catch (_: Exception) { Thread.sleep(100) }
            }
            rig.close()
            error("sim not ready: ${log.readText()}")
        }
    }
}
