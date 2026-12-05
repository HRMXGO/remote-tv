package app.remotetv.shared.testutil

import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI

/**
 * Runs the Python Samsung simulator (`hub/.venv/bin/python -m sim`) as a child process for JVM tests.
 * Readiness = the control API (port base + 0) answers `GET /_sim/state`.
 *
 * ```
 * SimProcess.start(extraArgs = listOf("--no-tls")).use { sim -> TvConfig.forSim(sim.portBase, tls = false) }
 * ```
 */
class SimProcess private constructor(val portBase: Int, private val proc: Process, val logFile: File) : AutoCloseable {

    val controlUrl: String get() = "http://127.0.0.1:$portBase"

    /** GET a control endpoint (e.g. "/_sim/state"); returns the body text. */
    fun get(path: String): String = http("GET", path, null)

    /** POST JSON to a control endpoint (e.g. "/_sim/power", """{"state":"standby"}"""). */
    fun post(path: String, json: String = "{}"): String = http("POST", path, json)

    private fun http(method: String, path: String, body: String?): String {
        val c = URI(controlUrl + path).toURL().openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 2000
        c.readTimeout = 5000
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        return try { c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }

    override fun close() {
        proc.destroy()
        if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly()
    }

    companion object {
        fun repoRoot(): File {
            for (c in listOfNotNull(System.getenv("REMOTETV_REPO"), System.getProperty("remotetv.repo")))
                if (File(c, "hub/.venv").exists()) return File(c)
            var d: File? = File("").absoluteFile
            while (d != null && !File(d, "hub/.venv").exists()) d = d.parentFile
            return d ?: error("repo root not found; set -Dremotetv.repo")
        }

        fun python(): File = File(repoRoot(), "hub/.venv/bin/python")

        /** Find a port base where base+0, +1, +2, +197 are free (range 28000..28900 by default). */
        fun freePortBase(from: Int = 28000, to: Int = 28900, step: Int = 10): Int {
            val starts = (from..to step step).shuffled()
            for (b in starts) {
                if (listOf(0, 1, 2, 197).all { portFree(b + it) }) return b
            }
            error("no free port base in $from..$to")
        }

        fun portFree(p: Int): Boolean = Ports.free(p)

        /** Start the simulator; extra args e.g. listOf("--no-tls", "--pairing", "deny", "--start-power", "standby"). */
        fun start(extraArgs: List<String> = emptyList(), portBase: Int = freePortBase(), timeoutMs: Long = 15_000): SimProcess {
            val log = File.createTempFile("sim-$portBase-", ".log")
            val cmd = listOf(python().absolutePath, "-m", "sim", "--port-base", portBase.toString()) + extraArgs
            val proc = ProcessBuilder(cmd).directory(repoRoot()).redirectErrorStream(true)
                .redirectOutput(log).start()
            val sim = SimProcess(portBase, proc, log)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) error("sim exited: ${log.readText()}")
                try { sim.get("/_sim/state"); return sim } catch (e: Exception) { Thread.sleep(100) }
            }
            sim.close()
            error("sim not ready in $timeoutMs ms: ${log.readText()}")
        }
    }
}
