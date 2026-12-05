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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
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
}
