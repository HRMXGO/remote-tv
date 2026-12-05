package app.remotetv.shared.core

import app.remotetv.shared.BrainConfig
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.Status
import app.remotetv.shared.ai.AiWake
import app.remotetv.shared.ai.FakeAiServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** RemoteBrain + power mode + AI on demand (mirrors the hub's _ai_keepalive, hub/tests/test_ai_wake.py). */
class BrainAiWakeTest {
    private val brains = mutableListOf<RemoteBrain>()
    private val servers = mutableListOf<FakeAiServer>()

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        brains.forEach { it.stop() }
        servers.forEach { it.close() }
    }

    private fun server() = FakeAiServer().also { servers += it }

    private fun brain(cfg: BrainConfig): RemoteBrain = runBlocking {
        RemoteBrain(cfg, MemoryStore(), emptyList(), driver = FakeTv()).also {
            brains += it
            it.aiLoadingPollMs = 50
        }
    }

    private fun powerCfg(srv: FakeAiServer, keepaliveMs: Long = 400) =
        BrainConfig(keyIntervalMs = 1).withPowerMode(srv.url + "/v1", srv.url).copy(aiKeepaliveMs = keepaliveMs)

    private suspend fun until(ms: Long = 5000, cond: () -> Boolean) = withTimeout(ms) { while (!cond()) delay(10) }

    @Test fun openingTheRemoteWakesTheAi() = runBlocking<Unit> {
        val srv = server()
        val b = brain(powerCfg(srv))
        assertEquals("off", b.state.value.ai)                // configured, not asked yet
        assertEquals(listOf("power"), b.capabilities.value.models)
        b.start()
        until { srv.count("POST /wake") == 1 }
        until { b.state.value.ai == "starting" }
        delay(600)
        assertEquals(1, srv.count("POST /wake"))             // no keepalive without setForeground
    }

    /** Owner's policy ("only while used"), as in the hub: keepalives only while the remote is used. */
    @Test fun keepaliveOnlyWhileTheRemoteIsUsed() = runBlocking<Unit> {
        val srv = server()
        val b = brain(powerCfg(srv, keepaliveMs = 100).copy(aiActiveWindowMs = 500))
        b.setForeground(true)                                 // on screen: wake once
        until { b.state.value.ai == "ready" }                 // status polled while it loads
        delay(450)
        assertEquals(1, srv.count("POST /wake"))              // on screen but unused: status only
        assertTrue(srv.count("GET /status") >= 5, "${srv.calls}")
        b.key("volume_up")                                    // used: wake now...
        until(300) { srv.count("POST /wake") == 2 }
        delay(300)
        b.key("volume_down")                                  // ...and every keepalive while used
        delay(900)
        val n = srv.count("POST /wake")
        assertTrue(n in 2 + 6..2 + 10, "$n wakes")
        delay(400)
        assertEquals(n, srv.count("POST /wake"), "unused again: status only")
        b.setForeground(false)
        delay(100)
        val calls = srv.calls.size
        delay(500)
        assertEquals(calls, srv.calls.size, "nothing is sent in the background")
        b.setForeground(true)
        until { srv.count("POST /wake") == n + 1 }            // back on screen: wakes right away
    }

    @Test fun anUnusedRemoteShowsTheAiAsleepAndASentenceWakesIt() = runBlocking<Unit> {
        val srv = server()
        val b = brain(powerCfg(srv, keepaliveMs = 100).copy(aiActiveWindowMs = 300))
        b.setForeground(true)
        until { b.state.value.ai == "ready" }
        srv.state = "off"                                     // the machine unloaded it (idle)
        until { b.state.value.ai == "off" }
        val st = srv.count("GET /status")
        delay(350)
        assertTrue(srv.count("GET /status") <= st + 4)        // "off" isn't polled every aiLoadingPollMs
        assertEquals(1, srv.count("POST /wake"))
        b.request("volume 20")                                // Tier 1 works, and counts as use
        until { srv.count("POST /wake") == 2 && b.state.value.ai != "off" }
    }

    @Test fun tier2WithTheModelAsleepWakesAndExplains() = runBlocking<Unit> {
        val srv = server()
        srv.chatStatus = 503; srv.chatReply = """{"error":"not loaded"}"""
        val b = brain(powerCfg(srv))
        val o = b.request("dim the lights and find a comedy")
        assertEquals(Status.FAILED, o.status)
        assertEquals(AiWake.MESSAGES["starting"], o.detail)
        assertEquals(1, srv.count("POST /wake"))
    }

    @Test fun withoutPowerModeNothingChanges() = runBlocking<Unit> {
        val b = brain(BrainConfig(keyIntervalMs = 1))
        assertEquals(AiWake.NONE, b.state.value.ai)
        assertEquals(emptyList(), b.capabilities.value.models)
        b.setForeground(true)
        delay(200)
        assertEquals(AiWake.NONE, b.state.value.ai)
    }

    @Test fun powerModeCanBeTurnedOnAndOff() = runBlocking<Unit> {
        val srv = server()
        val b = brain(BrainConfig(keyIntervalMs = 1))
        b.start()
        b.setForeground(true)
        b.configure(powerCfg(srv))
        until { b.capabilities.value.models == listOf("power") }
        until { srv.count("POST /wake") >= 1 }
        until { b.state.value.ai == "ready" }
        b.configure(BrainConfig(keyIntervalMs = 1))
        until { b.state.value.ai == AiWake.NONE && b.capabilities.value.models.isEmpty() }
        val n = srv.calls.size
        delay(600)
        assertEquals(n, srv.calls.size)
    }
}
