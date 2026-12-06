package app.remotetv.shared.tv

import app.remotetv.shared.AppInfo
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.Status
import app.remotetv.shared.bool
import app.remotetv.shared.int
import app.remotetv.shared.str
import app.remotetv.shared.testutil.SimProcess
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpMethod
import java.io.IOException
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SamsungTv against the Python simulator (the oracle); mirrors hub/tests/test_tv_driver.py + test_tv_pairing.py. */
class SamsungTvSimTest {
    private val YT = "111299001912"

    private fun SimProcess.state(): JsonObject = Json.parseToJsonElement(get("/_sim/state")).jsonObject
    private fun SimProcess.log(): List<JsonObject> = Json.parseToJsonElement(get("/_sim/log")).jsonArray.map { it.jsonObject }
    private fun SimProcess.keys(): List<JsonObject> = log().filter { it["kind"].str == "key" }

    private fun withSim(simArgs: List<String> = emptyList(), tls: Boolean = true,
                        cfg: (TvConfig) -> TvConfig = { it.copy(keyIntervalMs = 40) },
                        connect: Boolean = true,
                        http: HttpClient? = null,
                        body: suspend (SimProcess, SamsungTv, MemoryStore) -> Unit) {
        SimProcess.start(simArgs + (if (tls) emptyList() else listOf("--no-tls"))).use { sim ->
            val store = MemoryStore()
            val tv = SamsungTv(cfg(TvConfig.forSim(sim.portBase, tls = tls)), store, http)
            runBlocking {
                try {
                    if (connect) tv.connect()
                    body(sim, tv, store)
                } finally {
                    tv.close()
                    http?.close()
                }
            }
        }
    }

    /** A TV client whose app-status requests (GET applications/<id>) go through [hook]
     *  (the Kotlin side of the Python tests' monkeypatched `rest.app_status`). */
    private fun appStatusClient(hook: suspend (appId: String, send: suspend () -> HttpClientCall) -> HttpClientCall): HttpClient =
        createTvHttpClient { _, _ -> }.also { c ->
            c.plugin(HttpSend).intercept { req ->
                val url = req.url.buildString()
                if (req.method == HttpMethod.Get && "/applications/" in url) hook(url.substringAfterLast('/')) { execute(req) }
                else execute(req)
            }
        }

    @Test fun pairStoresTokenAndCertThenReconnectsWithoutPrompt() = withSim(connect = false) { sim, tv, store ->
        val states = mutableListOf<String>()
        tv.addListener { ev, d -> if (ev == "conn_state") states.add(d["state"].str!!) }
        assertFalse(tv.paired)
        tv.connect()
        assertEquals(ConnState.CONNECTED, tv.connectionState)
        assertTrue(tv.paired)
        val token = store.get("tv.token.127.0.0.1")
        assertNotNull(token)
        assertEquals(sim.state()["cert_sha256"].str, store.get("tv.cert.127.0.0.1"))
        tv.close()
        val tv2 = SamsungTv(TvConfig.forSim(sim.portBase), store)
        val states2 = mutableListOf<String>()
        tv2.addListener { ev, d -> if (ev == "conn_state") states2.add(d["state"].str!!) }
        tv2.connect()
        assertEquals(listOf("connecting", "connected"), states2)
        assertEquals(token, store.get("tv.token.127.0.0.1"))
        tv2.close()
    }

    @Test fun manualAllowReportsAwaitingAllow() = withSim(listOf("--pairing", "manual"), connect = false,
        cfg = { it.copy(promptDetectMs = 300) }) { sim, tv, _ ->
        coroutineScope {
            val job = async { tv.connect() }
            var waited = 0
            while (tv.connectionState != ConnState.AWAITING_ALLOW && waited < 3000) { delay(50); waited += 50 }
            assertEquals(ConnState.AWAITING_ALLOW, tv.connectionState)
            sim.post("/_sim/allow")
            job.await()
        }
        assertEquals(ConnState.CONNECTED, tv.connectionState)
    }

    @Test fun denyIsDenied() = withSim(listOf("--pairing", "deny"), connect = false) { _, tv, store ->
        val e = assertFailsWith<PairingException> { tv.connect() }
        assertEquals(ConnState.DENIED, e.state)
        assertEquals(ConnState.DENIED, tv.connectionState)
        assertNull(store.get("tv.token.127.0.0.1"))
        assertEquals(ConnState.DENIED, tv.pair())
    }

    @Test fun revokedTokenIsUnauthorizedAndCleared() = withSim { sim, tv, store ->
        tv.close()
        sim.post("/_sim/tokens/clear")
        sim.post("/_sim/pairing", """{"mode":"deny"}""")
        val tv2 = SamsungTv(TvConfig.forSim(sim.portBase), store)
        val e = assertFailsWith<PairingException> { tv2.connect() }
        assertEquals(ConnState.UNAUTHORIZED, e.state)
        assertNull(store.get("tv.token.127.0.0.1"))
        tv2.close()
    }

    @Test fun commandsNeverRaiseASurprisePrompt() = withSim(connect = false) { sim, tv, _ ->
        val r = tv.sendKey("KEY_HOME")
        assertEquals(Status.FAILED, r.status)
        assertEquals(false, r.data["delivered"].bool)
        assertEquals(0, sim.state()["pending_prompts"].int)
        assertTrue(sim.keys().isEmpty())
    }

    @Test fun keysAreSentOnceAndPaced() = withSim { sim, tv, _ ->
        val r = tv.sendKeys(listOf("KEY_UP", "KEY_DOWN", "KEY_LEFT"))
        assertEquals(Status.SENT_UNVERIFIED, r.status)
        assertEquals(3, r.data["sent"].int)
        delay(100)
        assertEquals(listOf("KEY_UP", "KEY_DOWN", "KEY_LEFT"), sim.keys().map { it["key"].str })
        val r2 = tv.sendKey("KEY_HOME", press = "Press")
        delay(100)
        assertEquals(Status.SENT_UNVERIFIED, r2.status)
        assertEquals("Press", sim.keys().last()["cmd"].str)
        assertEquals(Status.FAILED, tv.sendKey("KEY_HOME", press = "Bogus").status)
    }

    @Test fun launchAndAppList() = withSim { sim, tv, _ ->
        val apps = tv.listApps()
        assertTrue(apps.any { it.appId == YT && it.name == "YouTube" }, "$apps")
        val r = tv.launchApp(YT)
        assertEquals(Status.VERIFIED, r.status)
        assertEquals("samsung_rest", r.channel)
        assertEquals(YT, sim.state()["foreground"].str)
        val st = tv.getState()
        assertEquals(YT, st.app)
        val bad = tv.launchApp("9999999999")
        assertEquals(Status.FAILED, bad.status)
        assertEquals(true, bad.data["not_installed"].bool)
    }

    // launch_app content -> the WebSocket metaTag (REST can't carry launch data). Hub: test_launch_with_a_deep_link.
    @Test fun launchWithADeepLink() = withSim { sim, tv, _ ->
        val n = sim.log().size
        val r = tv.launchApp(YT, "search_query=lofi+beats")
        assertEquals(Status.VERIFIED, r.status)
        assertEquals("samsung_ws", r.channel)
        assertEquals(true, r.tool.args["deep_link"].bool)
        assertTrue("lofi" !in r.tool.args.toString())                    // the query itself isn't logged
        val launches = sim.log().drop(n).filter { it["kind"].str == "launch" }
        assertEquals(listOf(listOf("ws", "DEEP_LINK", "search_query=lofi+beats")),
            launches.map { listOf(it["channel"].str, it["action_type"].str, it["meta"].str) })
        val m = sim.log().size
        tv.launchApp(YT)                                                  // without one: REST first, as before
        assertEquals(listOf("rest"), sim.log().drop(m).filter { it["kind"].str == "launch" }.map { it["channel"].str })
    }

    @Test fun appListFallsBackToCatalogProbe() = withSim(listOf("--no-installed-apps"),
        cfg = { it.copy(installedAppsTimeoutMs = 300) }) { _, tv, _ ->
        val apps = tv.listApps()
        assertTrue(apps.any { it.appId == YT }, "$apps")
        assertTrue(apps.any { it.appId == "3201907018807" })
    }

    /** Real TU7000: app status is ~1.5 s and serialized; probing in parallel only times out. */
    @Test fun catalogProbeIsSerialAndSkipsAlternateIds() {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val http = appStatusClient { id, send ->
            calls += id
            val now = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
            try { delay(10); send() } finally { active.decrementAndGet() }
        }
        withSim(listOf("--no-installed-apps"), cfg = { it.copy(installedAppsTimeoutMs = 300) }, http = http) { _, tv, _ ->
            val apps = tv.listApps()
            assertEquals(1, peak.get())                              // one request at a time
            assertFalse("11101200001" in calls)                      // Netflix found on its first id
            assertTrue(apps.map { it.name }.containsAll(listOf("YouTube", "Netflix")), "$apps")
            assertEquals(calls.size, calls.toSet().size)
        }
    }

    @Test fun catalogProbeRetriesThenGivesUpWithoutCaching() {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val requests = AtomicInteger()
        val droppedOnce = Collections.synchronizedSet(mutableSetOf<String>())
        var flaky = true
        val http = appStatusClient { id, send ->
            requests.incrementAndGet()
            if (!flaky) return@appStatusClient send()
            calls += id
            if (id == YT && droppedOnce.add(id)) throw IOException("dropped")   // one dropped reply: retried
            if (calls.toSet().size > 3) throw IOException("timeout")            // then the TV goes away
            send()
        }
        withSim(listOf("--no-installed-apps"), cfg = { it.copy(installedAppsTimeoutMs = 300) }, http = http) { _, tv, _ ->
            val apps = tv.listApps()
            assertEquals(listOf(YT, YT), calls.take(2))
            assertTrue(apps.any { it.appId == YT }, "$apps")
            assertTrue(calls.size <= 3 + 1 + SamsungTv.PROBE_GIVE_UP_AFTER * SamsungTv.PROBE_ATTEMPTS, "$calls")
            flaky = false
            val before = requests.get()
            val again = tv.listApps()                                // partial list was not cached: full probe
            assertTrue(requests.get() > before)
            assertTrue(again.size > apps.size, "$again")
            val after = requests.get()
            assertEquals(again, tv.listApps())                       // the complete list is cached
            assertEquals(after, requests.get())
        }
    }

    /** App status stuck (e.g. queued behind a catalog probe): getState still reports power and volume,
     *  with only the app unknown, inside the brain's 4 s poll budget. Timed rather than wrapped in
     *  withTimeout, because net() turns an outer timeout into TvUnreachable (that would pass anyway). */
    @Test fun slowAppStatusLeavesOnlyTheAppUnknown() {
        val stuck = AtomicBoolean(false)
        val http = appStatusClient { _, send -> if (stuck.get()) delay(10_000); send() }
        withSim(http = http) { _, tv, _ ->
            assertEquals(Status.VERIFIED, tv.launchApp(YT).status)
            stuck.set(true)
            val t0 = System.nanoTime()
            val st = tv.getState()
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals("on", st.power)
            assertNull(st.app)
            assertNotNull(st.volume)
            assertTrue(ms < SamsungTv.STATE_APP_CHECK_MS + 1000, "getState took $ms ms")
        }
    }

    /** The TV's long names ("Spotify - Music and Podcasts") don't resolve; the catalog's do. Each
     *  answer is slower than the general REST timeout but within the app-status one. */
    @Test fun catalogProbeUsesCatalogNamesAndTheAppStatusTimeout(): Unit = runBlocking {
        val spotify = "3201606009684"
        val tubi = "3201504001965"
        val tvNames = mapOf(spotify to "Spotify - Music and Podcasts", tubi to "Tubi - Free Movies ＆ TV")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v2/applications/") { ex ->
            val name = tvNames[ex.requestURI.path.substringAfterLast('/')]
            if (name != null) Thread.sleep(300)
            val body = (if (name == null) """{"code":404,"message":"Not found"}"""
                else """{"id":"x","name":"$name","running":false,"visible":false}""").toByteArray()
            ex.sendResponseHeaders(if (name == null) 404 else 200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.executor = Executors.newCachedThreadPool()
        server.start()
        val tv = SamsungTv(TvConfig(host = "127.0.0.1", restPort = server.address.port, wsPort = 1, restTimeoutMs = 100),
            MemoryStore())
        try {
            assertEquals(listOf(AppInfo(spotify, "Spotify"), AppInfo(tubi, "Tubi")), tv.listApps())
        } finally {
            tv.close()
            server.stop(0)
        }
    }

    @Test fun volumeSetReadbackStepsAndMute() = withSim { _, tv, _ ->
        val r = tv.setVolume(35)
        assertEquals(Status.VERIFIED, r.status)
        assertEquals(35, tv.getVolume())
        val a = tv.adjustVolume(2)
        assertEquals(Status.VERIFIED, a.status, a.toString())
        assertEquals(37, tv.getVolume())
        val m = tv.setMute(true)
        assertEquals(Status.VERIFIED, m.status)
        assertEquals(true, tv.getMute())
        assertEquals(Status.VERIFIED, tv.setMute(false).status)
        val t = tv.toggleMute()
        assertEquals("toggled", t.detail)
        assertEquals(Status.SENT_UNVERIFIED, t.status)
    }

    @Test fun soundbarVolumeIsUnsupported() = withSim(cfg = { it.copy(audioOutput = "audio_system") }) { _, tv, _ ->
        assertEquals(Status.UNSUPPORTED, tv.setVolume(10).status)
        assertNull(tv.getVolume())
    }

    @Test fun textEntryNetworkText() = withSim { sim, tv, _ ->
        val imes = mutableListOf<String>()
        tv.addListener { ev, _ -> if (ev.startsWith("ms.remote.ime")) imes.add(ev) }
        sim.post("/_sim/ime", """{"open":true}""")
        delay(150)
        assertTrue(tv.imeOpen)
        val r = tv.sendText("star")
        assertEquals(Status.SENT_UNVERIFIED, r.status)
        assertEquals(true, r.data["ime_open"].bool)
        tv.sendText("star wars", submit = true)
        delay(150)
        assertEquals(listOf("star wars"), (sim.state()["submitted"] as JsonArray).map { it.str })
        assertFalse(tv.imeOpen)
        assertEquals(listOf("ms.remote.imeStart", "ms.remote.imeEnd"), imes)
        assertEquals("<redacted>", r.tool.args["text"].str)
        assertEquals(1, sim.log().count { it["kind"].str == "text_received_broadcast" })
        // Keyboard closed: nothing is sent, and the user is told why.
        val n = sim.log().size
        val closed = tv.sendText("x")
        assertEquals(Status.FAILED, closed.status)
        assertEquals("keyboard_closed", closed.data["reason"].str)
        assertTrue("search box" in closed.detail)
        assertTrue(sim.log().drop(n).none { it["kind"].str in setOf("text", "text_received_broadcast") })
    }

    // Real TV (2020 TU7000, 2026-12-05): text lands only after a textReceived broadcast in the same
    // keyboard session (one from an earlier keyboard was not enough: the TV left the search box), then
    // the TV commits it and closes the field (imeDone, no imeEnd). Hub: test_text_on_a_tv_that_commits_at_once.
    @Test fun textOnATvThatCommitsAtOnce() = withSim(cfg = { it.copy(textCommitWaitMs = 300) }) { sim, tv, _ ->
        sim.post("/_sim/faults", """{"text_needs_broadcast":true,"commit_on_text":true}""")
        sim.post("/_sim/ime", """{"open":true}""")
        delay(150)
        val r = tv.sendText("lofi", submit = true)
        assertEquals(Status.SENT_UNVERIFIED, r.status)
        assertEquals(true, r.data["committed"].bool)
        assertEquals("typed; the TV closed its keyboard", r.detail)
        assertFalse(tv.imeOpen)
        assertEquals(listOf("lofi"), (sim.state()["submitted"] as JsonArray).map { it.str })
        assertTrue(sim.log().none { it["kind"].str == "text_end" })          // no SendInputEnd after a commit
        // A second TV keyboard: the broadcast goes again before its first text.
        sim.post("/_sim/ime", """{"open":true}""")
        delay(150)
        tv.sendText("beats", submit = true)
        assertEquals(listOf("lofi", "beats"), (sim.state()["submitted"] as JsonArray).map { it.str })
        assertEquals(2, sim.log().count { it["kind"].str == "text_received_broadcast" })
    }

    @Test fun pointerMoves() = withSim { sim, tv, _ ->
        tv.movePointer(10, -4)
        tv.movePointer(5, 0)
        delay(100)
        assertEquals(listOf(15, -4), (sim.state()["pointer"] as JsonArray).map { it.int })
    }

    private fun powerKeysSent(sim: SimProcess) =
        sim.log().count { it["kind"].str == "key" && it["key"].str == "KEY_POWER" }

    // 2020 TU7000: after power-off REST says "standby" and the remote still accepts clients for ~2 min;
    // WoL is ignored ('Power On with Mobile' off), the power key wakes it.
    @Test fun powerKeyWakesFromNetworkStandby() = withSim(listOf("--net-standby", "5", "--wake-delay", "0.2", "--wol-ignored")) { sim, tv, _ ->
        assertEquals(Status.UNSUPPORTED, tv.powerKeyIfStandby().status)          // on: never a toggle
        assertEquals(0, powerKeysSent(sim))
        tv.sendKey("KEY_POWER")
        delay(300)
        assertEquals("standby", tv.getState().power)
        assertEquals(Status.SENT_UNVERIFIED, tv.wakeOnLan().status)
        delay(500)
        assertEquals("standby", tv.getState().power)                             // WoL ignored
        val k = tv.powerKeyIfStandby()
        assertEquals(Status.SENT_UNVERIFIED, k.status, k.detail)
        assertEquals("samsung_ws", k.channel)
        assertEquals("on", tv.waitUntilOn(5000, pollMs = 100).power)
        assertEquals(2, powerKeysSent(sim))
    }

    // Deep standby (nothing answers) and REST lingering without the remote: the power key is never sent.
    @Test fun powerKeyNeverGoesWithoutNetworkStandby() = withSim(listOf("--wake-delay", "0.2", "--rest-linger", "3")) { sim, tv, _ ->
        tv.sendKey("KEY_POWER")
        delay(300)
        assertEquals("standby", tv.getState().power)
        val linger = tv.powerKeyIfStandby()                                       // REST says standby, remote refused
        assertEquals(Status.FAILED, linger.status, linger.detail)
        assertEquals(false, linger.data["delivered"].bool)
        sim.post("/_sim/faults", """{"rest_linger": 0}""")
        sim.post("/_sim/power", """{"state":"on"}""")
        delay(300)
        sim.post("/_sim/power", """{"state":"standby"}""")
        delay(300)
        tv.getState()                                                             // REST down: deep standby
        val t0 = System.nanoTime()
        assertEquals(Status.UNSUPPORTED, tv.powerKeyIfStandby().status)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500, "no second REST read before WoL")
        assertEquals(1, powerKeysSent(sim))
    }

    @Test fun powerOffWolAndEvidence() = withSim(listOf("--wake-delay", "0.3")) { sim, tv, _ ->
        var st = tv.getState()
        assertEquals("on", st.power)
        assertEquals("weak", st.evidence["power"])
        assertNotNull(st.volume)
        tv.sendKey("KEY_POWER")
        delay(200)
        st = tv.getState()
        assertEquals("standby", st.power)
        assertEquals("weak", st.evidence["power"])
        val k = tv.sendKey("KEY_VOLUP")
        assertEquals(Status.FAILED, k.status)
        assertEquals(false, k.data["delivered"].bool)
        val w = tv.wakeOnLan()
        assertEquals(Status.SENT_UNVERIFIED, w.status)
        assertEquals("wol", w.channel)
        st = tv.waitUntilOn(5000, pollMs = 100)
        assertEquals("on", st.power)
        assertEquals("strong", st.evidence["power"])
        assertTrue(sim.log().any { it["kind"].str == "magic_packet" && it["valid"].bool == true })
        assertTrue(tv.waitWs(5000))
        assertEquals(Status.SENT_UNVERIFIED, tv.sendKey("KEY_HOME").status)
    }

    @Test fun wolLearnsMacFromDeviceInfo() = withSim(cfg = { it.copy(macWired = "", macWireless = "") }) { _, tv, _ ->
        tv.deviceInfo()
        val r = tv.wakeOnLan()
        assertEquals(Status.SENT_UNVERIFIED, r.status)
        assertEquals(listOf("02:00:5E:10:00:01"), (r.data["macs"] as JsonArray).map { it.str })
    }

    @Test fun reconnectsAfterDrop() = withSim(cfg = { it.copy(reconnectBackoffMs = listOf(100, 200, 500)) }) { _, tv, _ ->
        tv.dropForTest()
        var waited = 0
        delay(200)
        while (tv.connectionState != ConnState.CONNECTED && waited < 4000) { delay(50); waited += 50 }
        assertEquals(ConnState.CONNECTED, tv.connectionState)
        assertEquals(Status.SENT_UNVERIFIED, tv.sendKey("KEY_HOME").status)
    }

    /** The first pairing is accepted well inside the short prompt timeout used below. */
    private val FAST_ALLOW = listOf("--allow-delay", "0.05")

    private fun SimProcess.silentConnects() = log().count { it["kind"].str == "silent" }

    // Real TV (2020 TU7000, 2026-12-05): after a cold boot the remote socket opens but the TV says
    // nothing for ~30 s. That looked like an Allow prompt timing out, and the reconnect loop stopped
    // at "denied" for good. With a stored token it keeps trying (hub: test_tv_pairing.py).
    private val booting: (TvConfig) -> TvConfig = {
        it.copy(reconnectBackoffMs = listOf(100, 200), sleepPollMs = 300, allowTimeoutMs = 300, promptDetectMs = 100)
    }

    @Test fun reconnectKeepsTryingWhileTheTvBoots() = withSim(FAST_ALLOW, cfg = booting) { sim, tv, _ ->
        sim.post("/_sim/faults", """{"silent_connects":2}""")
        tv.dropForTest()
        var waited = 0
        delay(200)
        while (tv.connectionState != ConnState.CONNECTED && waited < 6000) { delay(50); waited += 50 }
        assertEquals(ConnState.CONNECTED, tv.connectionState)
        assertEquals(2, sim.silentConnects())
        assertEquals(Status.SENT_UNVERIFIED, tv.sendKey("KEY_HOME").status)
    }

    @Test fun reconnectGivesUpAfterRepeatedSilence() = withSim(FAST_ALLOW, cfg = booting) { sim, tv, _ ->
        sim.post("/_sim/faults", """{"silent_connects":100}""")   // a real Allow prompt nobody answers looks the same
        tv.dropForTest()
        var waited = 0
        while (!(sim.silentConnects() >= SILENT_CONNECT_LIMIT && tv.connectionState == ConnState.DENIED) && waited < 10_000) {
            delay(50); waited += 50
        }
        delay(1000)
        assertEquals(ConnState.DENIED, tv.connectionState)
        assertEquals(SILENT_CONNECT_LIMIT, sim.silentConnects())
    }

    @Test fun legacyPlainWsNoToken() = withSim(tls = false) { sim, tv, store ->
        assertEquals(ConnState.CONNECTED, tv.connectionState)
        assertTrue(tv.paired)
        assertNull(store.get("tv.token.127.0.0.1"))
        assertEquals(Status.SENT_UNVERIFIED, tv.sendKey("KEY_UP").status)
        delay(100)
        assertEquals("KEY_UP", sim.keys().last()["key"].str)
    }

    @Test fun unreachableTvFailsFast(): Unit = runBlocking {
        val tv = SamsungTv(TvConfig(host = "127.0.0.1", restPort = 1, wsPort = 2, upnpPort = 3, connectTimeoutMs = 1000), MemoryStore())
        try {
            val st = tv.getState()
            assertEquals("standby", st.power)
            assertEquals("weak", st.evidence["power"])
            val r = tv.launchApp(YT)
            assertEquals(Status.FAILED, r.status)
            assertEquals(false, r.data["delivered"].bool)
            assertTrue(tv.listApps().isEmpty())
            assertEquals(Status.FAILED, tv.setVolume(5).status)
            assertEquals(Status.UNSUPPORTED, tv.wakeOnLan().status)
            assertFailsWith<TvUnreachable> { tv.connect() }
        } finally {
            tv.close()
        }
    }

    @Test fun magicPacket() {
        val p = Wol.magicPacket("02:00:5E:10:00:01")
        assertEquals(102, p.size)
        assertEquals(0xFF.toByte(), p[0])
        assertEquals(0x5E.toByte(), p[8])
        assertFailsWith<IllegalArgumentException> { Wol.magicPacket("zz") }
    }

    @Test fun upnpXmlParsing() {
        val xml = "<s:Envelope><s:Body><u:GetVolumeResponse><CurrentVolume>17</CurrentVolume></u:GetVolumeResponse></s:Body></s:Envelope>"
        assertEquals("17", TvUpnp.field(xml, "CurrentVolume"))
        assertFailsWith<IllegalArgumentException> { TvUpnp.field(xml, "CurrentMute") }
    }
}
