package app.remotetv.android

import app.remotetv.android.ai.JsonPrompt
import app.remotetv.android.brain.AppSettings
import app.remotetv.shared.LinkState
import app.remotetv.shared.LocalModel
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.Status
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * App-level wiring against the Python simulator (wss + Allow prompt, like a real set):
 * the app's settings -> BrainConfig mapping, pairing, buttons, Tier 1, and the LocalModel
 * contract the Android adapters use (JSON text built with [JsonPrompt]), including the
 * shared validation/risk policy rejecting an unsafe model plan.
 */
class AppBrainSimTest {
    /** Stands in for Gemini Nano / LiteRT-LM: same JsonPrompt, scripted JSON answers. */
    class ScriptedModel : LocalModel {
        override val name = "scripted"
        var next: String = ""
        val seen = mutableListOf<ModelRequest>()
        override suspend fun isAvailable() = true
        override suspend fun complete(request: ModelRequest): ModelReply {
            seen += request
            JsonPrompt.system(request); JsonPrompt.user(request) // must not throw on real requests
            return ModelReply(text = next)
        }
    }

    companion object {
        private var sim: SimRig? = null
        private val model = ScriptedModel()
        private val store = MemoryStore()
        private var brain: RemoteBrain? = null

        @BeforeClass @JvmStatic fun up() {
            if (!SimRig.available()) return
            val s = SimRig.start()
            sim = s
            val settings = AppSettings(
                tvHost = "127.0.0.1", tvTls = true,
                tvRestPort = s.portBase + 1, tvWsPort = s.portBase + 2, tvUpnpPort = s.portBase + 197,
                inputs = "HDMI1=PlayStation",
            )
            brain = RemoteBrain(settings.toBrainConfig(), store, listOf(model))
        }

        @AfterClass @JvmStatic fun down() {
            runBlocking { runCatching { brain?.stop() } }
            sim?.close()
        }
    }

    private fun simState() = Json.parseToJsonElement(sim!!.get("/_sim/state")).jsonObject
    private fun simVolume() = simState()["volume"]!!.jsonPrimitive.int

    private fun ready(): RemoteBrain {
        assumeTrue("Python simulator not available (hub/.venv)", brain != null)
        val b = brain!!
        runBlocking {
            b.start()
            if (b.state.value.tv != LinkState.CONNECTED) {
                val r = b.pairTv()
                assertTrue(r.ok, "pairTv: ${r.message}")
            }
            withTimeout(15_000) { while (b.state.value.tv != LinkState.CONNECTED) delay(50) }
        }
        return b
    }

    @Test fun pairsAndStoresTheTokenOnThePhone() {
        ready()
        assertNotNull(store.get("tv.token.127.0.0.1"), "TV token should be stored under tv.token.<host>")
    }

    @Test fun volumeButtonMovesTheTv() = runBlocking {
        val b = ready()
        val before = simVolume()
        val o = b.key("volume_up")
        assertTrue(o.status == Status.VERIFIED || o.status == Status.SENT_UNVERIFIED, "status ${o.status}: ${o.detail}")
        withTimeout(5_000) { while (simVolume() != before + 1) delay(50) }
    }

    @Test fun fastPathOpensAnAppWithoutTheModel() = runBlocking {
        val b = ready()
        val calls = model.seen.size
        val o = b.request("open Netflix")
        assertEquals("tier1", o.tier, "outcome: $o")
        assertTrue(o.status == Status.VERIFIED || o.status == Status.SENT_UNVERIFIED, "status ${o.status}: ${o.detail}")
        assertEquals(calls, model.seen.size, "Tier 1 must not call the model")
        withTimeout(5_000) {
            while (simState()["foreground"]?.toString()?.contains("3201907018807") != true) delay(50)
        }
    }

    @Test fun modelJsonPlanIsValidatedAndRun() = runBlocking {
        val b = ready()
        b.tool("set_volume", Json.parseToJsonElement("""{"level":10}""").jsonObject)
        withTimeout(5_000) { while (simVolume() != 10) delay(50) }
        model.next = "```json\n{\"calls\":[{\"name\":\"set_volume\",\"args\":{\"level\":17}}]}\n```"
        val o = b.request("make it like it was yesterday evening")
        assertEquals("scripted", o.tier, "outcome: $o")
        assertTrue(o.status == Status.VERIFIED || o.status == Status.SENT_UNVERIFIED, "status ${o.status}: ${o.detail}")
        withTimeout(5_000) { while (simVolume() != 17) delay(50) }
        val req = model.seen.last()
        assertTrue(req.toolsJson.contains("set_volume"))
        assertTrue(req.user.contains("yesterday evening"))
    }

    @Test fun unsafeModelPlanNeverReachesTheTv() = runBlocking {
        val b = ready()
        sim!!.post("/_sim/log/clear")
        // A model trying to press OK (Enter) when the user never asked for it (risk policy 6.11 rule 2).
        model.next = """{"calls":[{"name":"press_keys","args":{"keys":["KEY_ENTER"],"repeat":3,"interval_ms":100}}]}"""
        val o = b.request("whatever is on screen just get rid of it somehow")
        assertTrue(o.status != Status.VERIFIED && o.status != Status.SENT_UNVERIFIED, "unsafe plan ran: $o")
        delay(300)
        assertFalse(sim!!.get("/_sim/log").contains("KEY_ENTER"), "KEY_ENTER reached the TV")
    }

    @Test fun gibberishModelOutputFailsSafely() = runBlocking {
        val b = ready()
        model.next = "Sure! I'd be happy to help you with your TV."
        val o = b.request("do the thing with the stuff on the telly")
        assertTrue(o.status == Status.FAILED || o.status == Status.UNSUPPORTED, "outcome: $o")
    }

    @Test fun savedStoreColdStartWarmReuseDropAndFirstKeyWithoutExplicitPairingFallback() = runBlocking<Unit> {
        assumeTrue("Python simulator not available (hub/.venv)", SimRig.available())
        SimRig.start(listOf("--pairing", "auto", "--allow-delay", "0.05")).use { freshSim ->
            val savedStore = MemoryStore()
            val settings = AppSettings(
                tvHost = "127.0.0.1", tvTls = true,
                tvRestPort = freshSim.portBase + 1, tvWsPort = freshSim.portBase + 2, tvUpnpPort = freshSim.portBase + 197,
            )
            // Initial one-time explicit pairing to populate the saved encrypted store.
            val setupBrain = RemoteBrain(settings.toBrainConfig(), savedStore, emptyList())
            try {
                assertTrue(setupBrain.pairTv().ok)
                assertNotNull(savedStore.get("tv.token.127.0.0.1"))
            } finally {
                setupBrain.stop()
            }
            val token = savedStore.get("tv.token.127.0.0.1")!!
            freshSim.post("/_sim/log/clear")

            // Cold start with a brand-new brain and NO pairTv() fallback anywhere.
            val timings = CopyOnWriteArrayList<Triple<String, Long, String>>()
            val coldBrain = RemoteBrain(settings.toBrainConfig().copy(statePollMs = 150, keyIntervalMs = 20), savedStore, emptyList())
                .also { it.timingLog = { ev, ms, d -> timings += Triple(ev, ms, d) } }
            try {
                coldBrain.startSaved()
                withTimeout(5_000) { while (coldBrain.state.value.tv != LinkState.CONNECTED) delay(15) }

                fun simLog() = Json.parseToJsonElement(freshSim.get("/_sim/log")).jsonArray.map { it.jsonObject }
                assertEquals(0, simLog().count { it["kind"]?.jsonPrimitive?.content == "allow_prompt" },
                    "cold start from saved store must never prompt Allow")
                assertEquals(1, simLog().count { it["kind"]?.jsonPrimitive?.content == "client_open" })

                // First key works immediately after authenticated readiness.
                val volBefore = Json.parseToJsonElement(freshSim.get("/_sim/state")).jsonObject["volume"]!!.jsonPrimitive.int
                val k1 = coldBrain.key("volume_up")
                assertEquals(Status.SENT_UNVERIFIED, k1.status, k1.detail)
                withTimeout(3_000) {
                    while (Json.parseToJsonElement(freshSim.get("/_sim/state")).jsonObject["volume"]!!.jsonPrimitive.int != volBefore + 1) delay(25)
                }

                // Warm foreground resume reuses the healthy connection with zero extra WS opens.
                coldBrain.resumeSaved()
                assertEquals(LinkState.CONNECTED, coldBrain.state.value.tv)
                assertEquals(1, simLog().count { it["kind"]?.jsonPrimitive?.content == "client_open" })

                // Session drop (TV enters standby and drops WS) moves link offline immediately, then recovers when TV is back on.
                freshSim.post("/_sim/power", """{"state":"standby"}""")
                withTimeout(5_000) { while (coldBrain.state.value.tv == LinkState.CONNECTED) delay(25) }
                assertTrue(coldBrain.state.value.tv != LinkState.CONNECTED, "dropped session must leave CONNECTED")

                freshSim.post("/_sim/power", """{"state":"on"}""")
                withTimeout(8_000) { while (coldBrain.state.value.tv != LinkState.CONNECTED) delay(40) }
                assertEquals(LinkState.CONNECTED, coldBrain.state.value.tv)

                // Key works again after recovery, and still ZERO Allow prompts across the entire lifecycle.
                val k2 = coldBrain.key("volume_down")
                assertEquals(Status.SENT_UNVERIFIED, k2.status, k2.detail)
                withTimeout(3_000) {
                    while (Json.parseToJsonElement(freshSim.get("/_sim/state")).jsonObject["volume"]!!.jsonPrimitive.int != volBefore) delay(25)
                }
                assertEquals(0, simLog().count { it["kind"]?.jsonPrimitive?.content == "allow_prompt" },
                    "no Allow prompt allowed across cold start, warm resume, drop, and recovery")

                // Redacted timing hooks captured events without leaking host or token.
                assertTrue(timings.any { it.first == "authenticated" }, "timings=$timings")
                assertTrue(timings.any { it.first == "reused_session" }, "timings=$timings")
                val serialized = timings.joinToString(" ")
                assertFalse("127.0.0.1" in serialized, "host must not appear in timing logs")
                assertFalse(token in serialized, "token must not appear in timing logs")
            } finally {
                coldBrain.stop()
            }
        }
    }
}
