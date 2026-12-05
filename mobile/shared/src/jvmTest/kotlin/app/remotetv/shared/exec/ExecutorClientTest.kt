package app.remotetv.shared.exec

import app.remotetv.shared.Status
import app.remotetv.shared.jsonOf
import app.remotetv.shared.str
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExecutorClientTest {
    private val rig = ExecRig
    private val empty = JsonObject(emptyMap())

    private fun plain() = ExecutorClient({ TcpTransport("127.0.0.1", rig.plainPort, tls = false) })
    private fun tls(pin: String?) = ExecutorClient({ TcpTransport("127.0.0.1", rig.tlsPort, tls = true, pinSha256 = pin) })

    private fun withClient(c: ExecutorClient, block: suspend (ExecutorClient) -> Unit): Unit = runBlocking {
        try { withTimeout(30_000) { block(c) } } finally { c.shutdown() }
    }

    private fun newLog(before: Int) = rig.logEntries().drop(before)

    @Test
    fun helloAndCaps() = withClient(plain()) { c ->
        val caps = c.capabilities()
        assertEquals(true, caps["kbd"])
        assertEquals(true, caps["cec"])
        assertEquals(false, caps["wol"])
        val h = assertNotNull(c.helloInfo())
        assertEquals("mock", h["backend"].str)
        assertTrue(c.connected)
    }

    @Test
    fun hidKeyTapReachesMockTv() = withClient(plain()) { c ->
        val n = rig.logEntries().size
        val ops = ExecutorOps(c)
        val s = ops.hidKey("up")
        assertEquals(Status.SENT_UNVERIFIED, s.status, s.detail)
        assertEquals("hid", s.channel)
        val s2 = ops.hidKey("KEY_HOME")             // Samsung name -> F5
        assertEquals(Status.SENT_UNVERIFIED, s2.status)
        val hid = newLog(n).filter { it["ch"].str == "hid" }
        assertTrue(hid.any { it["report"].str?.contains("52") == true }, "no Up report in $hid")
        assertTrue(hid.any { it["report"].str?.contains("3e") == true }, "no F5 report in $hid")
        val timed = c.callTimed("hid.key", jsonOf("iface" to "kbd", "usage" to 0x51, "mods" to 0, "action" to "tap"))
        assertTrue(timed.reply.ok)
        assertTrue((timed.doneUs ?: 0) >= (timed.rxUs ?: Long.MAX_VALUE))
    }

    @Test
    fun hidTypeAndSeqBatches() = withClient(plain()) { c ->
        val ops = ExecutorOps(c)
        val (step, onTv) = ops.hidType("", "Hi!")
        assertEquals(Status.SENT_UNVERIFIED, step.status, step.detail)
        assertEquals("Hi!", onTv)
        assertEquals("typed 3 of 3 keys", step.detail)
        val (edit, onTv2) = ops.hidType("Hix", "Hi there")
        assertEquals("Hi there", onTv2)
        assertEquals("7", step.copy(data = edit.data).data["total"].toString())   // 1 backspace + 6 chars
        val (bad, onTv3) = ops.hidType("ab", "abé")
        assertEquals(Status.FAILED, bad.status)
        assertEquals("ab", onTv3)
        val r = c.call("hid.seq", jsonOf("iface" to "kbd", "keys" to listOf(listOf(0, 4), listOf(0, 5)), "interval_ms" to 0))
        assertTrue(r.ok, r.toString())
        assertEquals("2", r.r["sent"].toString())
    }

    @Test
    fun irSamsung32AndCecWake() = withClient(plain()) { c ->
        val n = rig.logEntries().size
        val ops = ExecutorOps(c)
        val ir = ops.irKey("power_on")
        assertEquals(Status.SENT_UNVERIFIED, ir.status, ir.detail)
        assertEquals("ir", ir.channel)
        val cec = ops.cecWake()
        assertEquals(Status.SENT_UNVERIFIED, cec.status, cec.detail)
        assertEquals("on", ops.cecPowerStatus())
        val log = newLog(n)
        assertTrue(log.any { it["ch"].str == "ir" && it["code"].str == "0xE0E09966" }, "no IR power_on in $log")
        assertEquals(Status.UNSUPPORTED, ops.irKey("netflix").status)
        assertEquals("configured", ops.usbState())
        assertNotNull(ops.health())     // sys.health unsupported on the Pi mock -> falls back to status.get
    }

    @Test
    fun unsupportedAndUnknownOps() = withClient(plain()) { c ->
        val r = c.call("wol.tx", jsonOf("mac" to "aa:bb:cc:dd:ee:ff", "count" to 1, "interval_ms" to 10))
        assertFalse(r.ok)
        assertEquals("E_UNSUPPORTED", r.err)
        assertEquals("not_delivered", r.delivery)
        assertEquals(Status.UNSUPPORTED, toStep(app.remotetv.shared.ToolCall("x"), "hid", r).status)
        val u = c.call("bogus.op", empty)
        assertFalse(u.ok)
        assertEquals("not_delivered", u.delivery, u.toString())
        // still usable after errors
        assertTrue(c.call("heartbeat", empty).ok)
    }

    @Test
    fun ttlExpiryBehindLongSequence() = withClient(plain()) { c -> kotlinx.coroutines.coroutineScope {
        val keys = List(40) { listOf(0, 0x04) }
        val long = async { c.call("hid.seq", jsonOf("iface" to "kbd", "keys" to keys, "interval_ms" to 20), 5000) }
        delay(100)
        val late = c.call("hid.key", jsonOf("iface" to "kbd", "usage" to 0x52, "mods" to 0, "action" to "tap"), 50)
        assertEquals("E_EXPIRED", late.err, late.toString())
        assertEquals("not_delivered", late.delivery)
        assertTrue(long.await().ok)
    } }

    @Test
    fun tlsPinnedOkTofuAndMismatch() {
        withClient(tls(rig.pin)) { c ->
            assertTrue(c.call("heartbeat", empty).ok)
            assertEquals(rig.pin, (c.lastTransport as TcpTransport).observedPinSha256)
        }
        withClient(tls(null)) { c ->
            assertEquals(true, c.capabilities()["kbd"])
            assertEquals(rig.pin, (c.lastTransport as TcpTransport).observedPinSha256)   // TOFU: store this
        }
        val wrong = "00".repeat(32)
        withClient(tls(wrong)) { c ->
            val r = c.call("hid.key", jsonOf("iface" to "kbd", "usage" to 0x52, "mods" to 0, "action" to "tap"))
            assertEquals("E_CONN", r.err)
            assertEquals("not_delivered", r.delivery)
            assertTrue(c.lastError?.contains("pin") == true, c.lastError)
            assertFalse(c.capabilities().values.any { it })
        }
    }

    @Test
    fun unreachableIsNotDelivered() = withClient(ExecutorClient({ TcpTransport("127.0.0.1", rig.freePort(29850), tls = false) }, connectTimeoutMs = 500)) { c ->
        val r = c.call("hid.key", empty)
        assertEquals("E_CONN", r.err)
        assertEquals("not_delivered", r.delivery)
        assertNull(c.helloInfo())
    }

    @Test
    fun reconnectsAfterCloseAndResubscribes() = withClient(plain()) { c ->
        val got = mutableListOf<String>()
        c.onEvent { ev, d, _ -> got += "$ev:${d["state"].str}" }
        assertTrue(c.subscribe("status").ok)
        c.close()
        assertFalse(c.connected)
        // next call reconnects (hello again, seq restarts) and re-issues the subscription
        assertTrue(c.call("heartbeat", empty).ok)
        assertTrue(c.call("usb.rebind", jsonOf("variant" to "mouse+consumer"), 5000).ok)
        val deadline = System.currentTimeMillis() + 3000
        while (got.none { it.startsWith("usb.state") } && System.currentTimeMillis() < deadline) delay(50)
        assertTrue(c.call("usb.rebind", jsonOf("variant" to "kbd+mouse+consumer"), 5000).ok)
        assertTrue(got.any { it.startsWith("usb.state") }, "events: $got")
    }

    @Test
    fun nullClient() = runBlocking {
        val n = NullExecutorClient()
        val r = n.call("hid.key", empty)
        assertEquals("E_UNSUPPORTED", r.err)
        assertEquals("not_delivered", r.delivery)
        assertFalse(n.capabilities().values.any { it })
        assertEquals(Status.UNSUPPORTED, ExecutorOps(n).hidKey("up").status)
        assertEquals(JsonPrimitive("not_delivered"), ExecutorOps(n).hidKey("up").data["delivery"])
    }
}
