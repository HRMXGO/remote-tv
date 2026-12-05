package app.remotetv.shared.exec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit

/**
 * Test rig: the Python mock executor (Unix socket) plus two TCP bridges (plain, TLS) from
 * exec_tcp_bridge.py, started once per JVM and stopped by a shutdown hook.
 */
object ExecRig {
    val repo = File(System.getProperty("remotetv.repo") ?: error("remotetv.repo not set"))
    val hub = File(repo, "hub")
    val python = File(hub, ".venv/bin/python").absolutePath
    val dir: File = Files.createTempDirectory("rx").toFile()
    val sock = File(dir, "x.sock")
    val log = File(dir, "log.jsonl")
    private val procs = mutableListOf<Process>()
    val plainPort: Int
    val tlsPort: Int
    val pin: String

    init {
        Runtime.getRuntime().addShutdownHook(Thread { procs.forEach { it.destroyForcibly() }; dir.deleteRecursively() })
        start(listOf(python, "-m", "remotetv_exec", "--mock", "--socket", sock.absolutePath,
            "--mock-tv-power", "on", "--mock-log", log.absolutePath), hub)
        val deadline = System.currentTimeMillis() + 15_000
        while (!sock.exists()) {
            check(System.currentTimeMillis() < deadline) { "mock executor did not start" }
            Thread.sleep(50)
        }
        // self-signed cert for the TLS bridge
        val cert = File(dir, "c.pem"); val key = File(dir, "k.pem")
        val p = ProcessBuilder("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
            "-nodes", "-keyout", key.absolutePath, "-out", cert.absolutePath, "-days", "1", "-subj", "/CN=rtv-exec")
            .redirectErrorStream(true).start()
        p.inputStream.readAllBytes(); check(p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0) { "openssl failed" }
        val x509 = cert.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
        pin = spkiSha256(x509)
        val script = File(javaClass.classLoader.getResource("exec_tcp_bridge.py")!!.toURI()).absolutePath
        plainPort = freePort()
        startBridge(script, plainPort, emptyList())
        tlsPort = freePort(plainPort + 1)
        startBridge(script, tlsPort, listOf("--cert", cert.absolutePath, "--key", key.absolutePath))
    }

    private fun start(cmd: List<String>, cwd: File): Process =
        ProcessBuilder(cmd).directory(cwd).redirectErrorStream(true)
            .redirectOutput(File(dir, "proc${procs.size}.out")).start().also { procs += it }

    private fun startBridge(script: String, port: Int, extra: List<String>) {
        start(listOf(python, "-I", script, "--unix", sock.absolutePath, "--port", "$port") + extra, dir)
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            try { Socket("127.0.0.1", port).close(); return } catch (_: Exception) {}
            check(System.currentTimeMillis() < deadline) { "bridge on $port did not start" }
            Thread.sleep(50)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun freePort(from: Int = 0): Int = app.remotetv.shared.testutil.Ports.ephemeral()

    fun logEntries(): List<JsonObject> =
        if (!log.exists()) emptyList() else log.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
}
