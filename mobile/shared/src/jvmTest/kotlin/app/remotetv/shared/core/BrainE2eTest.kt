package app.remotetv.shared.core

import app.remotetv.shared.BrainConfig
import app.remotetv.shared.BrainPrompt
import app.remotetv.shared.LinkState
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.Status
import app.remotetv.shared.bool
import app.remotetv.shared.exec.ExecRig
import app.remotetv.shared.exec.ExecutorClient
import app.remotetv.shared.exec.TcpTransport
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs
import app.remotetv.shared.testutil.SimProcess
import app.remotetv.shared.tv.SamsungTv
import app.remotetv.shared.tv.TvConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.boolean
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End to end, no hub: RemoteBrain (phone) -> Python Samsung simulator over WSS/REST/UPnP, and
 * -> Python mock executor (the gadget stand-in) over TCP+TLS with a pinned key, where the mock
 * executor drives the same simulated TV (`--mock-sim`).
 */
class BrainE2eTest {
    private val closers = mutableListOf<() -> Unit>()

    @AfterTest
    fun tearDown() { closers.reversed().forEach { runCatching { it() } } }

    private fun simState(sim: SimProcess) = Json.parseToJsonElement(sim.get("/_sim/state")).jsonObject

    /** Mock executor bound to [sim] + TLS bridge; returns (port, pin). */
    private fun gadgetFor(sim: SimProcess): Pair<Int, String> {
        val dir = Files.createTempDirectory("rge").toFile()
        val sock = File(dir, "x.sock")
        val py = ExecRig.python
        val ex = ProcessBuilder(py, "-m", "remotetv_exec", "--mock", "--socket", sock.absolutePath,
            "--mock-tv-power", "standby", "--mock-sim", sim.controlUrl)
            .directory(ExecRig.hub).redirectErrorStream(true).redirectOutput(File(dir, "exec.out")).start()
        closers += { ex.destroyForcibly(); dir.deleteRecursively() }
        val deadline = System.currentTimeMillis() + 15_000
        while (!sock.exists()) { check(System.currentTimeMillis() < deadline) { "mock exec did not start" }; Thread.sleep(50) }
        // reuse ExecRig's cert (its pin is known)
        val script = File(javaClass.classLoader.getResource("exec_tcp_bridge.py")!!.toURI()).absolutePath
        val port = app.remotetv.shared.testutil.Ports.ephemeral()
        val certDir = ExecRig.dir
        val br = ProcessBuilder(py, "-I", script, "--unix", sock.absolutePath, "--port", "$port",
            "--cert", File(certDir, "c.pem").absolutePath, "--key", File(certDir, "k.pem").absolutePath)
            .directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "bridge.out")).start()
        closers += { br.destroyForcibly() }
        while (runCatching { Socket("127.0.0.1", port).close(); false }.getOrDefault(true)) {
            check(System.currentTimeMillis() < deadline) { "bridge did not start" }; Thread.sleep(50)
        }
        return port to ExecRig.pin
    }

    @Test fun pairsAndControlsTvFromConfig() = runBlocking<Unit> {
        val sim = SimProcess.start(); closers += { sim.close() }
        val b = Python.brain(BrainConfig(tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
            tvUpnpPort = sim.portBase + 197, keyIntervalMs = 20))
        closers += { runBlocking { b.stop() } }
        assertTrue(b.state.value.tv != LinkState.CONNECTED)
        val pr = b.pairTv()
        assertTrue(pr.ok, pr.message)
        assertEquals(LinkState.CONNECTED, b.state.value.tv)

        assertEquals(Status.SENT_UNVERIFIED, b.key("volume_up").status)
        val v = b.tool("set_volume", jsonOf("level" to 25))
        assertEquals(Status.VERIFIED, v.status, v.detail)
        assertEquals(25, simState(sim)["volume"]!!.jsonPrimitive.int)

        val apps = b.apps()
        assertTrue(apps.any { it.name == "Netflix" }, "$apps")
        val o = b.request("open netflix")
        assertEquals("tier1", o.tier)
        assertEquals(Status.VERIFIED, o.status, o.detail)

        val m = b.request("mute")
        assertTrue(m.status == Status.VERIFIED, m.detail)
        assertTrue(simState(sim)["muted"]!!.jsonPrimitive.boolean)

        // loudness guard with confirmation, end to end
        coroutineScope {
            val p = async { b.prompts.first() }
            val req = async { b.request("set the volume to 80") }
            val pr2: BrainPrompt = withTimeout(5000) { p.await() }
            b.answer(pr2.id, "Confirm")
            assertEquals(Status.VERIFIED, req.await().status)
        }
        assertEquals(80, simState(sim)["volume"]!!.jsonPrimitive.int)

        // Typing needs the TV's own keyboard open (network_text reaches nothing else).
        assertEquals(Status.FAILED, b.tool("type_text", jsonOf("text" to "hello", "submit" to false)).status)
        sim.post("/_sim/ime", """{"open":true}""")
        delay(150)
        val t = b.tool("type_text", jsonOf("text" to "hello", "submit" to false))
        assertTrue(t.status == Status.SENT_UNVERIFIED || t.status == Status.VERIFIED, t.detail)
    }

    private suspend fun simOffThenOn(simArgs: List<String>): Pair<SimProcess, app.remotetv.shared.Outcome> {
        val sim = SimProcess.start(simArgs); closers += { sim.close() }
        val store = MemoryStore()
        val tv = SamsungTv(TvConfig.forSim(sim.portBase).copy(keyIntervalMs = 20), store)
        val b = RemoteBrain(
            BrainConfig(tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
                tvUpnpPort = sim.portBase + 197, keyIntervalMs = 20, wakeTimeoutMs = 2500, uiReadyMs = 10),
            store, emptyList(), driver = tv,
        )
        closers += { runBlocking { b.stop() } }
        assertTrue(b.pairTv().ok)
        val off = b.key("power_off")
        assertTrue(off.status == Status.VERIFIED || off.status == Status.SENT_UNVERIFIED, off.detail)
        withTimeout(5000) { while (simState(sim)["power"]!!.jsonPrimitive.content == "on") delay(100) }
        delay(300)
        return sim to b.key("power_on")
    }

    // The owner's 2020 TU7000 (2026-12-05): WoL ignored, but network standby takes the power key.
    @Test fun powerOnFromNetworkStandbyEndToEnd() = runBlocking<Unit> {
        val (sim, on) = simOffThenOn(listOf("--net-standby", "20", "--wake-delay", "0.3", "--wol-ignored"))
        assertEquals(Status.VERIFIED, on.status, on.detail)
        assertEquals("on", simState(sim)["power"]!!.jsonPrimitive.content)
    }

    @Test fun powerOnInDeepStandbyFailsWithWhatToDo() = runBlocking<Unit> {
        val (sim, on) = simOffThenOn(listOf("--wake-delay", "0.3", "--wol-ignored"))
        assertEquals(Status.FAILED, on.status, on.detail)
        assertTrue(on.detail.endsWith(PowerSequencer.NOT_ON), on.detail)
        assertEquals("standby", simState(sim)["power"]!!.jsonPrimitive.content)
    }

    @Test fun deniedPairingIsReported() = runBlocking<Unit> {
        val sim = SimProcess.start(listOf("--pairing", "deny")); closers += { sim.close() }
        val b = Python.brain(BrainConfig(tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
            tvUpnpPort = sim.portBase + 197))
        closers += { runBlocking { b.stop() } }
        val pr = b.pairTv()
        assertTrue(!pr.ok)
        assertEquals(LinkState.DENIED, pr.state, pr.message)
    }

    @Test fun gadgetPowersTvOnViaCecAndTypesOverHid() = runBlocking<Unit> {
        val sim = SimProcess.start(listOf("--start-power", "standby")); closers += { sim.close() }
        val (port, pin) = gadgetFor(sim)
        val store = MemoryStore()
        val tv = SamsungTv(TvConfig.forSim(sim.portBase), store)
        val ex = ExecutorClient({ TcpTransport("127.0.0.1", port, true, pin) })
        val b = RemoteBrain(BrainConfig(keyIntervalMs = 20, wakeTimeoutMs = 15_000, uiReadyMs = 200), store, emptyList(), tv, ex)
        closers += { runBlocking { b.stop() } }
        b.start()
        withTimeout(10_000) { while (b.state.value.gadget != LinkState.CONNECTED) delay(50) }
        assertTrue(b.capabilities.value.gadget["cec"] == true, "${b.capabilities.value.gadget}")
        assertEquals(listOf("network_text", "hid_typing"), b.capabilities.value.textMethods)

        val on = b.request("turn on the tv")
        assertEquals(Status.VERIFIED, on.status, on.detail)
        assertEquals("on", simState(sim)["power"]!!.jsonPrimitive.content)
        b.pairTv()

        val k = b.key("ok")
        assertTrue(k.status == Status.SENT_UNVERIFIED, k.detail)
        val t = b.text("abc")
        assertEquals("hid", t.channel, t.detail)

        val off = b.key("power_off")
        assertTrue(off.status == Status.VERIFIED || off.status == Status.SENT_UNVERIFIED, off.detail)
        assertEquals("cec", off.channel)
        withTimeout(5000) { while (simState(sim)["power"]!!.jsonPrimitive.content == "on") delay(100) }
    }

    @Test fun gadgetPairingTofuThenPinMismatch() = runBlocking<Unit> {
        val sim = SimProcess.start(); closers += { sim.close() }
        val (port, pin) = gadgetFor(sim)
        val store = MemoryStore()
        val b = RemoteBrain(BrainConfig(), store, emptyList())
        closers += { runBlocking { b.stop() } }
        val r1 = b.pairGadget("127.0.0.1", port, null)
        assertTrue(r1.ok, r1.message)
        assertEquals(pin, r1.pinSha256)
        assertEquals(pin, store.get("gadget.pin.127.0.0.1"))
        val r2 = b.pairGadget("127.0.0.1", port, "00".repeat(32))
        assertTrue(!r2.ok, "wrong pin must fail")
        assertEquals(LinkState.UNREACHABLE, b.state.value.gadget)
    }

    @Test fun disconnectedWakeSendsFirstLoopbackUdpPacketBeforeSlowRestAndRejectsMalformedMac() = runBlocking<Unit> {
        // Loopback blackhole REST socket accepts TCP connections and never answers (simulating deep standby).
        val blackhole = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val accepted = CopyOnWriteArrayList<Socket>()
        val acceptor = Thread {
            while (!blackhole.isClosed) {
                try { accepted += blackhole.accept() } catch (_: Exception) { break }
            }
        }.apply { isDaemon = true; start() }
        closers += {
            runCatching { blackhole.close() }
            accepted.forEach { runCatching { it.close() } }
        }

        // 1. Valid saved MAC: first WoL magic packet must arrive over loopback UDP immediately (< 200 ms, never waiting on REST).
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { rx ->
            rx.soTimeout = 2000
            val store = MemoryStore()
            val tv = SamsungTv(
                TvConfig(
                    host = "127.0.0.1", restPort = blackhole.localPort, wsPort = 1, upnpPort = 1,
                    wolHost = "127.0.0.1", wolPort = rx.localPort, macWired = "02:00:5E:10:00:02",
                    restTimeoutMs = 2000, autoReconnect = false,
                ),
                store,
            )
            val timings = CopyOnWriteArrayList<Triple<String, Long, String>>()
            val b = RemoteBrain(
                BrainConfig(tvHost = "127.0.0.1", wakeTimeoutMs = 400, uiReadyMs = 5_000, statePollMs = 60_000),
                store, emptyList(), driver = tv,
            ).also { it.timingLog = { ev, ms, d -> timings += Triple(ev, ms, d) } }
            closers += { runBlocking { b.stop() } }

            val t0 = monoMs()
            val job = launch(kotlinx.coroutines.Dispatchers.IO) { b.wakeTv() }
            val buf = ByteArray(200)
            val pkt = DatagramPacket(buf, buf.size)
            rx.receive(pkt)
            val packetLatencyMs = monoMs() - t0
            assertEquals(102, pkt.length)
            assertTrue(packetLatencyMs < 300, "first UDP WoL packet took $packetLatencyMs ms (must fire before REST)")
            job.join()
            assertTrue(timings.any { it.first == "wake_first_packet" && it.second < 300 }, "timings=$timings")
        }

        // 2. Malformed MAC is rejected honestly with FAILED and zero UDP packets.
        val badTv = SamsungTv(
            TvConfig(
                host = "127.0.0.1", restPort = blackhole.localPort, wsPort = 1, upnpPort = 1,
                wolHost = "127.0.0.1", wolPort = 1, macWired = "00:00:00:00:00:00", autoReconnect = false,
            ),
            MemoryStore(),
        )
        val bBad = RemoteBrain(
            BrainConfig(tvHost = "127.0.0.1", wakeTimeoutMs = 400, statePollMs = 60_000),
            MemoryStore(), emptyList(), driver = badTv,
        )
        closers += { runBlocking { bBad.stop() } }
        val resBad = bBad.wakeTv()
        assertEquals(Status.FAILED, resBad.status)
        assertTrue("invalid" in resBad.detail.lowercase(), resBad.detail)
    }

    @Test fun slowBootBeyondWakeTimeoutStillRelinksAutomaticallyWithSavedToken() = runBlocking<Unit> {
        val sim = SimProcess.start(listOf("--wake-delay", "0.9", "--allow-delay", "0.05"))
        closers += { sim.close() }
        val store = MemoryStore()
        // Pair once while awake so token is saved in store.
        val initTv = SamsungTv(TvConfig.forSim(sim.portBase).copy(keyIntervalMs = 20), store)
        initTv.connect()
        initTv.close()

        // Put sim into standby and start a fresh brain with a short wakeTimeoutMs (300 ms < 900 ms boot).
        sim.post("/_sim/power", """{"state":"standby"}""")
        delay(150)
        sim.post("/_sim/log/clear")

        val tv = SamsungTv(TvConfig.forSim(sim.portBase).copy(keyIntervalMs = 20, silentExhaustionDenied = false), store)
        val b = RemoteBrain(
            BrainConfig(
                tvHost = "127.0.0.1", tvRestPort = sim.portBase + 1, tvWsPort = sim.portBase + 2,
                tvUpnpPort = sim.portBase + 197, keyIntervalMs = 20, wakeTimeoutMs = 300,
                uiReadyMs = 10, statePollMs = 60_000,
            ),
            store, emptyList(), driver = tv,
        ).also { it.wakeRelinkPollMs = 100 }
        closers += { runBlocking { b.stop() } }

        val o = b.wakeTv()
        assertEquals(Status.FAILED, o.status, "wake command times out before 900 ms boot finishes")
        assertEquals(false, o.data["power_verified"].bool)
        // Background boot relinking must automatically connect once the TV finishes booting.
        withTimeout(5000) { while (b.state.value.tv != LinkState.CONNECTED) delay(30) }
        assertEquals(LinkState.CONNECTED, b.state.value.tv)
        assertEquals("on", simState(sim)["power"]!!.jsonPrimitive.content)
        val log = Json.parseToJsonElement(sim.get("/_sim/log")).toString()
        assertTrue("allow_prompt" !in log, "background boot relink must not prompt")
    }

    private object Python {
        fun brain(cfg: BrainConfig) = RemoteBrain(cfg, MemoryStore(), emptyList())
    }
}
