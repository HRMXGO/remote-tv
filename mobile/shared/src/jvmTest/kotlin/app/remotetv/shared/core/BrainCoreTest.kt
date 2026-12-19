package app.remotetv.shared.core

import app.remotetv.shared.str

import app.remotetv.shared.BrainConfig
import kotlinx.serialization.json.JsonNull
import app.remotetv.shared.ToolCall
import app.remotetv.shared.AppInfo
import app.remotetv.shared.BrainPrompt
import app.remotetv.shared.InputPort
import app.remotetv.shared.KeyboardState
import app.remotetv.shared.LocalModel
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ModelToolCall
import app.remotetv.shared.ModelUnavailable
import app.remotetv.shared.Outcome
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.Status
import app.remotetv.shared.TVState
import app.remotetv.shared.bool
import app.remotetv.shared.int
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Brain behaviour on FakeTv / FakeExecutor / scripted models (mirrors hub/tests/test_brain_core.py). */
class BrainCoreTest {
    private val brains = mutableListOf<RemoteBrain>()

    @AfterTest
    fun tearDown() = runBlocking<Unit> { brains.forEach { it.stop() } }

    private class Scripted(override val name: String = "scripted", val script: (ModelRequest) -> ModelReply) : LocalModel {
        val seen = mutableListOf<ModelRequest>()
        override suspend fun isAvailable() = true
        override suspend fun complete(request: ModelRequest): ModelReply { seen += request; return script(request) }
    }

    private fun brain(
        tv: FakeTv = FakeTv(),
        exec: ExecutorPort? = null,
        models: List<LocalModel> = emptyList(),
        cfg: BrainConfig = BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 2000, uiReadyMs = 10,
            inputs = listOf(InputPort("HDMI1", "PlayStation"))),
    ): RemoteBrain = runBlocking {
        val b = RemoteBrain(cfg, MemoryStore(), models, driver = tv, executor = exec)
        brains += b
        b.start()
        // wait for warm-up (catalog + state)
        withTimeout(5000) { while (b.state.value.power == null && tv.power == "on") delay(10) }
        if (exec != null) withTimeout(5000) { while (b.capabilities.value.gadget.isEmpty()) delay(10) }
        b
    }

    @Test fun keyTap() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        val o = b.key("volume_up")
        assertEquals(Status.SENT_UNVERIFIED, o.status)
        assertEquals("samsung_ws", o.channel)
        assertEquals(listOf("KEY_VOLUP"), tv.keys)
        assertEquals(Status.FAILED, b.key("nope").status)
    }

    @Test fun holdRepeatsWithCreditsAndUp() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        assertEquals(Status.SENT_UNVERIFIED, b.keyDown("down", "h1").status)
        repeat(6) { delay(100); b.keyHold("h1") }
        val up = b.keyUp("h1")
        val repeats = up.data["repeats"].int!!
        assertTrue(repeats in 1..6, "repeats=$repeats")
        assertEquals(1 + repeats, tv.keys.count { it == "KEY_DOWN" })
        delay(400)
        assertEquals(1 + repeats, tv.keys.count { it == "KEY_DOWN" }, "no repeats after up")
    }

    @Test fun holdStalledLinkCostsAtMostTwo() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        b.keyDown("down", "h2")
        delay(1500)  // no refresh at all
        assertTrue(tv.keys.size <= 3, "keys=${tv.keys}")
        b.keyUp("h2")
    }

    @Test fun keysFallBackToHidOnlyWhenProvablyUndelivered() = runBlocking<Unit> {
        val tv = FakeTv(); val ex = FakeExecutor(); val b = brain(tv, ex)
        tv.failKeys = true
        val o = b.key("up")
        assertEquals("hid", o.channel)
        assertEquals("hid.key", ex.calls.last().first)
        assertEquals(82, ex.calls.last().second["usage"].int)
    }

    @Test fun setVolumeVerifiedAndSoundbarUnsupported() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        val o = b.tool("set_volume", jsonOf("level" to 20))
        assertEquals(Status.VERIFIED, o.status); assertEquals(20, tv.volume)
        val b2 = brain(FakeTv(), cfg = BrainConfig(audioOutput = "cec_audio", keyIntervalMs = 1))
        assertEquals(Status.UNSUPPORTED, b2.tool("set_volume", jsonOf("level" to 20)).status)
        assertEquals("relative", b2.state.value.volumeMode)
    }

    @Test fun launchAppAndUnknownApp() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        val o = b.tool("launch_app", jsonOf("app" to "netflix", "content" to null))
        assertEquals(Status.VERIFIED, o.status)
        assertEquals("Netflix is open", o.detail)
        assertEquals(listOf("3201907018807"), tv.launches)
        assertEquals(Status.FAILED, b.tool("launch_app", jsonOf("app" to "Zzzflix", "content" to null)).status)
        assertTrue(b.apps().any { it.name == "YouTube" })
    }

    @Test fun launchContentIsADeepLinkOnlyFromDirectCalls() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        assertEquals(Status.VERIFIED, b.tool("launch_app", jsonOf("app" to "YouTube", "content" to "v=abc123")).status)
        assertEquals(listOf<String?>("v=abc123"), tv.metaTags)
        assertEquals(Status.FAILED, b.tool("launch_app", jsonOf("app" to "YouTube", "content" to "a\nb")).status)
        assertEquals(1, tv.metaTags.size)
        b.request("open youtube")                                         // Tier 1: never a deep link
        assertEquals(listOf<String?>("v=abc123", null), tv.metaTags)
        for (origin in listOf("tier1", "tier2")) {
            val v = PlanValidator.validate(listOf(ToolCall("launch_app", jsonOf("app" to "YouTube", "content" to "v=abc123"))),
                origin, "", Catalog(CoreConfig()).also { it.seed(listOf(AppInfo("111299001912", "YouTube"))) }, null, "on")
            assertTrue(v.errors.isEmpty(), "${v.errors}")
            assertEquals(JsonNull, v.calls[0].args["content"])
        }
    }

    @Test fun muteSetterAndSwitchInput() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        assertEquals(Status.VERIFIED, b.tool("mute", jsonOf("on" to true)).status)
        assertTrue(tv.muted)
        val o = b.tool("switch_input", jsonOf("source" to "playstation"))
        assertEquals(Status.SENT_UNVERIFIED, o.status)
        assertEquals("KEY_HDMI1", tv.keys.last())
    }

    @Test fun powerOnFromStandbyViaWol() = runBlocking<Unit> {
        val tv = FakeTv(power = "standby", connected = false); val b = brain(tv)
        val o = b.key("power_on")
        assertEquals(Status.VERIFIED, o.status, o.detail)
        assertEquals("wol", o.channel)
        assertTrue(tv.wolCount >= 1)
        assertEquals("on", tv.power)
    }

    @Test fun powerOnFailsHonestly() = runBlocking<Unit> {
        val tv = FakeTv(power = "standby", connected = false, wakeDelayMs = 60_000)
        val b = brain(tv, cfg = BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 600, uiReadyMs = 10))
        val o = b.tool("power", jsonOf("state" to "on"))
        assertEquals(Status.FAILED, o.status)
        assertEquals(PowerSequencer.NOT_ON, o.detail)
        assertTrue("Power On with Mobile" in o.detail && "Use its remote" in o.detail)
        assertEquals(PowerSequencer.HINT_POWER_ON_WITH_MOBILE, o.data["hint"].str)
    }

    @Test fun powerOnFromNetworkStandbyWithThePowerKey() = runBlocking<Unit> {
        // 2020 TU7000: WoL ignored ('Power On with Mobile' off), but in network standby the power key wakes it.
        val tv = FakeTv(power = "standby", connected = false).also { it.netStandby = true; it.wolIgnored = true }
        val b = brain(tv)
        val o = b.key("power_on")
        assertEquals(Status.VERIFIED, o.status, o.detail)
        assertEquals("samsung_ws", o.channel)
        assertEquals(1, tv.powerKeys)
        assertTrue(tv.wolCount >= 1)                                   // WoL still goes, after the key
        assertEquals("on", tv.power)
        // Already on: neither is sent again.
        assertEquals("TV is already on", b.key("power_on").detail)
        assertEquals(1, tv.powerKeys)
    }

    @Test fun powerOffNetworkKeyWithStrongEvidence() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        val o = b.key("power_off")
        assertTrue(o.status == Status.VERIFIED || o.status == Status.SENT_UNVERIFIED, o.detail)
        assertEquals("KEY_POWER", tv.keys.last())
    }

    @Test fun powerWithExecutorUsesCec() = runBlocking<Unit> {
        val tv = FakeTv(); val ex = FakeExecutor(); val b = brain(tv, ex)
        b.tool("power", jsonOf("state" to "off"))
        assertTrue(ex.calls.any { it.first == "cec.tx" && it.second["opcode"].int == 0x36 }, "${ex.calls}")
        assertTrue("KEY_POWER" !in tv.keys)
    }

    @Test fun networkTextAndHidTyping() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        assertEquals(Status.SENT_UNVERIFIED, b.text("hel").status)
        b.text("hello", submit = true)
        assertEquals(listOf("hel" to false, "hello" to true), tv.texts)

        val ex = FakeExecutor(); val b2 = brain(FakeTv(), ex)
        assertEquals(listOf("network_text", "hid_typing"), b2.capabilities.value.textMethods)
        b2.text("hel")
        b2.text("help")
        val seqs = ex.calls.filter { it.first == "hid.seq" }
        assertEquals(2, seqs.size)
        // second revision: one backspace? no: "hel" -> "help" appends only 'p' (usage 19)
        assertEquals("[[0,19]]", seqs[1].second["keys"].toString())
    }

    @Test fun secretTextStaysOutOfOutcomes() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        val seen = mutableListOf<Outcome>()
        val w = b.watchOutcomes { seen += it }
        val o = b.text("hunter2", submit = true, secret = true)
        assertEquals(Status.SENT_UNVERIFIED, o.status)
        assertEquals(listOf("hunter2" to true), tv.texts)          // still typed on the TV
        assertEquals("<secret>", o.input)
        assertTrue(o.data.isEmpty(), "${o.data}")                  // not even its length
        // The USB keyboard can't type 'é': the detail says so without echoing the secret.
        val b2 = brain(FakeTv(), FakeExecutor())
        val bad = b2.text("pässword", submit = false, secret = true)
        assertEquals(Status.FAILED, bad.status)
        assertFalse("ä" in bad.detail, bad.detail)
        assertTrue("ä" in b2.text("pässword").detail)              // not secret: the detail names it
        delay(100); w.close()
        assertTrue(seen.none { "hunter2" in it.toString() }, "$seen")
    }

    @Test fun keyboardStateMirrorsTheHub() = runBlocking<Unit> {
        val b = brain(FakeTv())
        assertNull(b.keyboard.value)
        val k = b.openKeyboard()
        assertEquals(KeyboardState(true, k.session, "network_text", "no gadget keyboard; uses the TV's on-screen keyboard",
            "user", "any", 256), k)
        assertEquals(k, b.openKeyboard())                          // same session until submit/close
        b.text("abc", submit = true)
        assertFalse(b.keyboard.value!!.open)
        val k2 = b.openKeyboard()
        assertTrue(k2.session != k.session)
        assertEquals(k2.session, b.setKeyboardMethod("hid_typing").session)
        assertEquals("hid_typing is not available", b.keyboard.value!!.reason)
        assertEquals("network_text", b.keyboard.value!!.method)
        assertFalse(b.closeKeyboard()!!.open)

        // With the gadget's USB keyboard: hid_typing, limited to the US layout; the phone can switch.
        val g = brain(FakeTv(), FakeExecutor())
        val h = g.openKeyboard()
        assertEquals("hid_typing", h.method)
        assertEquals(KeyboardManager.US_CHARSET, h.charset)
        assertTrue('a' in h.charset && 'é' !in h.charset && ' ' in h.charset)
        val n = g.setKeyboardMethod("network_text")
        assertEquals("network_text" to "chosen on the phone", n.method to n.reason)
        assertEquals("any", n.charset)
        assertEquals("hid_typing", g.setKeyboardMethod("auto").method)
    }

    @Test fun nlTier1UndoAgain() = runBlocking<Unit> {
        val tv = FakeTv(volume = 10); val b = brain(tv)
        val o = b.request("turn it up by 3")
        assertEquals("tier1", o.tier)
        assertEquals(Status.VERIFIED, o.status, o.detail)
        assertEquals(13, tv.volume)
        assertTrue(o.undoable)
        assertEquals(Status.VERIFIED, b.request("undo").status)
        assertEquals(10, tv.volume)
        b.request("again")
        assertEquals(7, tv.volume)
        assertEquals(Status.VERIFIED, b.request("open netflix").status)
        assertEquals(Status.FAILED, b.request("open zzzflix please").status)
    }

    @Test fun loudnessGuardAsksAndRuns() = runBlocking<Unit> {
        val tv = FakeTv(volume = 10); val b = brain(tv)
        coroutineScope {
            val prompt = async { b.prompts.first() }
            val req = async { b.request("set volume to 90") }
            val p: BrainPrompt = withTimeout(3000) { prompt.await() }
            assertTrue("90" in p.question, p.question)
            val viaAnswer = b.answer(p.id, "Yes")
            val o = req.await()
            assertEquals(Status.VERIFIED, o.status, o.detail)
            assertEquals(o.id, viaAnswer.id)
            assertEquals(90, tv.volume)
        }
    }

    @Test fun loudnessGuardDeclined() = runBlocking<Unit> {
        val tv = FakeTv(volume = 10); val b = brain(tv)
        coroutineScope {
            val prompt = async { b.prompts.first() }
            val req = async { b.request("volume 95") }
            b.answer(withTimeout(3000) { prompt.await() }.id, "No")
            assertEquals(Status.CANCELLED, req.await().status)
            assertEquals(10, tv.volume)
        }
    }

    @Test fun tier2ScriptedModelToolCalls() = runBlocking<Unit> {
        val tv = FakeTv()
        val m = Scripted { ModelReply(calls = listOf(ModelToolCall("launch_app", """{"app":"YouTube","content":null}"""))) }
        val b = brain(tv, models = listOf(m))
        val o = b.request("put on something with cat videos")
        assertEquals(Status.VERIFIED, o.status, o.detail)
        assertEquals("scripted", o.tier)
        assertEquals(listOf("111299001912"), tv.launches)
        assertTrue(m.seen.single().user.contains("cat videos"))
    }

    @Test fun tier2JsonTextAndFallthrough() = runBlocking<Unit> {
        val tv = FakeTv()
        val broken = object : LocalModel {
            override val name = "broken"
            override suspend fun isAvailable() = true
            override suspend fun complete(request: ModelRequest): ModelReply = throw ModelUnavailable()
        }
        val json = Scripted("json") { ModelReply(text = "```json\n{\"calls\":[{\"name\":\"set_volume\",\"args\":{\"level\":15}}]}\n```") }
        val b = brain(tv, models = listOf(broken, json))
        val o = b.request("make it a comfortable level")
        assertEquals(Status.VERIFIED, o.status, o.detail)
        assertEquals("json", o.tier)
        assertEquals(15, tv.volume)
    }

    @Test fun noModelFailsClosed() = runBlocking<Unit> {
        val b = brain(FakeTv())
        val o = b.request("put on something relaxing")
        assertEquals(Status.FAILED, o.status)
        assertTrue("couldn't turn that into a safe action" in o.detail)
    }

    @Test fun pinTypingIsRefused() = runBlocking<Unit> {
        val tv = FakeTv()
        val m = Scripted { ModelReply(calls = listOf(ModelToolCall("type_text", """{"text":"1234","submit":true}"""))) }
        val b = brain(tv, models = listOf(m))
        val o = b.request("enter my parental pin 1234 in the box")
        assertTrue(o.status != Status.VERIFIED && o.status != Status.SENT_UNVERIFIED, "${o.status} ${o.detail}")
        assertTrue(tv.texts.isEmpty())
    }

    @Test fun tier1RefusesToTypeSecrets() = runBlocking<Unit> {
        val tv = FakeTv(); val b = brain(tv)
        assertEquals(Status.UNSUPPORTED, b.request("type my password hunter2").status)
        assertTrue(tv.texts.isEmpty())
        assertEquals(Status.SENT_UNVERIFIED, b.request("type breaking bad").status)
        assertEquals(listOf("breaking bad" to false), tv.texts)
    }

    @Test fun preemptCancelsRunningSequence() = runBlocking<Unit> {
        val tv = FakeTv(); tv.keyDelayMs = 100
        val b = brain(tv)
        coroutineScope {
            val req = async { b.request("right 10 times") }
            delay(250)
            b.key("home")
            val o = req.await()
            assertEquals(Status.CANCELLED, o.status, o.detail)
            assertTrue(tv.keys.count { it == "KEY_RIGHT" } < 10)
        }
    }

    @Test fun outcomesFeedAndState() = runBlocking<Unit> {
        val tv = FakeTv(volume = 30); val b = brain(tv)
        val seen = mutableListOf<Outcome>()
        val h = b.watchOutcomes { seen += it }
        delay(50)
        b.key("mute")
        b.request("volume 20")
        delay(200)
        h.close()
        assertEquals(2, seen.size)
        withTimeout(6000) { while (b.state.value.volume != 20) delay(50) }
        assertEquals("on", b.state.value.power)
        assertEquals(app.remotetv.shared.LinkState.CONNECTED, b.state.value.tv)
    }

    @Test fun wakeTvReportsMissingOrFailedWolHonestlyAndNeverToggles() = runBlocking<Unit> {
        val noMac = FakeTv(power = "standby", connected = false).also { it.wolUnsupported = true }
        val b1 = brain(noMac, cfg = BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 400, uiReadyMs = 10))
        val o1 = b1.wakeTv()
        assertEquals(Status.FAILED, o1.status)
        assertTrue("MAC" in o1.detail, o1.detail)
        assertEquals(false, o1.data["power_verified"].bool)
        assertEquals(false, o1.data["control_ready"].bool)

        val failedWol = FakeTv(power = "standby", connected = false).also { it.wolFailed = true }
        val b2 = brain(failedWol, cfg = BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 400, uiReadyMs = 10))
        val o2 = b2.wakeTv()
        assertEquals(Status.FAILED, o2.status)
        assertTrue("no datagrams sent" in o2.detail, o2.detail)

        // Disconnected wake must never send a racing KEY_POWER toggle even if netStandby is set.
        val netStandbyTv = FakeTv(power = "standby", connected = false).also { it.netStandby = true }
        val b3 = brain(netStandbyTv, cfg = BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 1000, uiReadyMs = 10))
        val o3 = b3.wakeTv()
        assertEquals(Status.VERIFIED, o3.status, o3.detail)
        assertEquals("wol", o3.channel)
        assertEquals(0, netStandbyTv.powerKeys, "fast WoL wake must not send KEY_POWER toggle")
        assertEquals(1, netStandbyTv.wolCount)
    }

    @Test fun wakeTvCoalescesDuplicateTapsAndSkipsUiReadyWaitForDefaultLeave() = runBlocking<Unit> {
        val tv = FakeTv(power = "standby", connected = false, wakeDelayMs = 150)
        // uiReadyMs is 4000 ms, default landing is "leave": must NOT sleep 4000 ms.
        val b = RemoteBrain(
            BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 1500, uiReadyMs = 4_000, landing = "leave", statePollMs = 60_000),
            MemoryStore(), emptyList(), driver = tv,
        )
        brains += b
        val t0 = monoMs()
        val results = coroutineScope {
            val a = async { b.wakeTv() }
            val c = async { b.wakeTv() }
            val d = async { b.wakeTv() }
            listOf(a.await(), c.await(), d.await())
        }
        val elapsed = monoMs() - t0
        assertEquals(1, tv.wolCount, "duplicate taps must coalesce into a single WoL burst")
        assertTrue(results.all { it.status == Status.VERIFIED }, "$results")
        assertTrue(results.all { it.data["power_verified"].bool == true })
        assertTrue(results.all { it.data["control_ready"].bool == true })
        assertTrue(elapsed < 1500, "default leave must skip fixed uiReadyMs wait ($elapsed ms)")

        // Custom landing ("home") preserves uiReadyMs wait and sends KEY_HOME.
        val tvHome = FakeTv(power = "standby", connected = false, wakeDelayMs = 30)
        val bHome = RemoteBrain(
            BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 1500, uiReadyMs = 220, landing = "home", statePollMs = 60_000),
            MemoryStore(), emptyList(), driver = tvHome,
        )
        brains += bHome
        val t1 = monoMs()
        val oHome = bHome.wakeTv()
        val homeElapsed = monoMs() - t1
        assertEquals(Status.VERIFIED, oHome.status, oHome.detail)
        assertTrue("went Home" in oHome.detail, oHome.detail)
        assertTrue("KEY_HOME" in tvHome.keys, "${tvHome.keys}")
        assertTrue(homeElapsed >= 200, "custom landing must keep uiReadyMs wait ($homeElapsed ms)")
    }

    @Test fun disconnectedWakeNeverInventsStrongEvidenceFromWeakUnknownBaseline() = runBlocking<Unit> {
        // TV answers REST "on" with only WEAK evidence and cannot authenticate WS (unpaired):
        // disconnected wake has UNKNOWN baseline and must NOT invent a transition to VERIFIED.
        val weakUnpaired = object : TvDriver by FakeTv(power = "on", connected = false) {
            override val paired: Boolean = false
            override suspend fun getState(): TVState = TVState(power = "on", evidence = mapOf("power" to "weak"))
        }
        val b = RemoteBrain(
            BrainConfig(keyIntervalMs = 1, wakeTimeoutMs = 350, uiReadyMs = 10, statePollMs = 60_000),
            MemoryStore(), emptyList(), driver = weakUnpaired,
        )
        brains += b
        val o = b.wakeTv()
        assertEquals(Status.FAILED, o.status, "weak REST on unknown baseline without WS auth must not claim VERIFIED")
        assertEquals(false, o.data["power_verified"].bool)
    }

    @Test fun hostChangeClearsRouterMacsSoExecutorNeverSendsStaleWol() = runBlocking<Unit> {
        val ex = FakeExecutor(caps = mapOf("wol" to true, "cec" to false))
        val tv = FakeTv(power = "standby", connected = false).also { it.wolUnsupported = true }
        val b = RemoteBrain(
            BrainConfig(tvHost = "192.0.2.10", tvMac = "AA:BB:CC:DD:EE:01", wakeTimeoutMs = 300, uiReadyMs = 10, statePollMs = 60_000),
            MemoryStore(), emptyList(), driver = tv, executor = ex,
        )
        brains += b
        b.start()
        withTimeout(3000) { while (b.capabilities.value.gadget.isEmpty()) delay(10) }
        // Switch to TV B with no MAC: router.cfg.tvMacs must immediately drop TV A's MAC.
        b.configure(BrainConfig(tvHost = "192.0.2.20", tvMac = null, wakeTimeoutMs = 300, uiReadyMs = 10, statePollMs = 60_000))
        val o = b.wakeTv()
        assertEquals(Status.FAILED, o.status)
        assertTrue(ex.calls.none { it.first == "wol.tx" }, "stale MAC must not be sent to executor: ${ex.calls}")
    }
}
