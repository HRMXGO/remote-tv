package app.remotetv.shared.tv

import app.remotetv.shared.MemoryStore
import app.remotetv.shared.Status
import app.remotetv.shared.bool
import app.remotetv.shared.int
import app.remotetv.shared.str
import app.remotetv.shared.testutil.SimProcess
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
                        body: suspend (SimProcess, SamsungTv, MemoryStore) -> Unit) {
        SimProcess.start(simArgs + (if (tls) emptyList() else listOf("--no-tls"))).use { sim ->
            val store = MemoryStore()
            val tv = SamsungTv(cfg(TvConfig.forSim(sim.portBase, tls = tls)), store)
            runBlocking {
                try {
                    if (connect) tv.connect()
                    body(sim, tv, store)
                } finally {
                    tv.close()
                }
            }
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

    @Test fun appListFallsBackToCatalogProbe() = withSim(listOf("--no-installed-apps"),
        cfg = { it.copy(installedAppsTimeoutMs = 300) }) { _, tv, _ ->
        val apps = tv.listApps()
        assertTrue(apps.any { it.appId == YT }, "$apps")
        assertTrue(apps.any { it.appId == "3201907018807" })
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
    }

    @Test fun pointerMoves() = withSim { sim, tv, _ ->
        tv.movePointer(10, -4)
        tv.movePointer(5, 0)
        delay(100)
        assertEquals(listOf(15, -4), (sim.state()["pointer"] as JsonArray).map { it.int })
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
