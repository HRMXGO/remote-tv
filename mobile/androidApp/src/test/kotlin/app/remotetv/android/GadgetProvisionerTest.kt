package app.remotetv.android

import app.remotetv.android.gadget.BleUnavailable
import app.remotetv.android.gadget.FoundGadget
import app.remotetv.android.gadget.GadgetBle
import app.remotetv.android.gadget.GadgetClientKey
import app.remotetv.android.gadget.GadgetGatt
import app.remotetv.android.gadget.GadgetProvisioner
import app.remotetv.android.gadget.GadgetProvisioner.Phase
import app.remotetv.android.gadget.GadgetScanner
import app.remotetv.android.gadget.GattEvent
import app.remotetv.android.gadget.GattException
import app.remotetv.shared.MemoryStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The provisioning state machine against a scripted gadget that behaves like the firmware
 * (ble_prov.cpp): `status` is notified on every change, the key result arrives on `status.key`
 * after the write is acknowledged, and "connecting" is set before the Wi-Fi write is answered.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GadgetProvisionerTest {
    private val pin = "8c1e" + "0123456789abcdef".repeat(3) + "89abcdef0123"
    private val infoJson = """{"id":"rtvg-3f2a9c","fw":"0.1.0","proto":[1],"caps":{"kbd":true,"wol":true},""" +
        """"pin_sha256":"$pin","port":7878,"keys":0}"""
    private val fixedKey = GadgetClientKey("and-0011aabb", "ab".repeat(32))
    private val target = FoundGadget("AA:BB:CC:DD:EE:FF", "RemoteTV-3f2a9c", -50)

    /** A scripted gadget. [onKey] / [onWifi] run after the write is acknowledged (as on the device). */
    private class FakeGadget(
        var chars: Set<UUID> = setOf(GadgetBle.INFO, GadgetBle.WIFI, GadgetBle.STATUS, GadgetBle.KEY),
        var info: String,
        var status: String = """{"state":"idle","port":7878}""",
    ) : GadgetGatt {
        val ops = mutableListOf<String>()
        val written = mutableMapOf<UUID, String>()
        val flow = MutableSharedFlow<GattEvent>(extraBufferCapacity = 64)
        var connectError: Exception? = null
        var connectHangs = false
        var writeError: Map<UUID, GattException> = emptyMap()
        var onKey: (FakeGadget) -> Unit = { it.notifyStatus("""{"state":"idle","port":7878,"key":"ok"}""") }
        var onWifi: (FakeGadget) -> Unit = { it.notifyStatus("""{"state":"connecting","port":7878,"key":"ok"}""") }
        var closed = false

        fun notifyStatus(json: String, cutAt: Int? = null) {
            status = json
            val bytes = json.toByteArray()
            flow.tryEmit(GattEvent.Notified(GadgetBle.STATUS, cutAt?.let { bytes.copyOf(it) } ?: bytes))
        }

        override suspend fun connect() {
            ops += "connect"
            connectError?.let { throw it }
            if (connectHangs) awaitCancellation()
        }
        override val characteristics: Set<UUID> get() = chars
        override suspend fun read(uuid: UUID): ByteArray {
            ops += "read ${name(uuid)}"
            return when (uuid) {
                GadgetBle.INFO -> info.toByteArray()
                GadgetBle.STATUS -> status.toByteArray()
                else -> throw GattException("no such characteristic")
            }
        }
        override suspend fun write(uuid: UUID, value: ByteArray) {
            ops += "write ${name(uuid)}"
            writeError[uuid]?.let { throw it }
            written[uuid] = String(value)
            when (uuid) {
                GadgetBle.KEY -> onKey(this)
                GadgetBle.WIFI -> onWifi(this)
            }
        }
        override suspend fun subscribe(uuid: UUID) { ops += "subscribe ${name(uuid)}" }
        override val events: Flow<GattEvent> = flow
        override fun close() { closed = true }

        private fun name(u: UUID) = when (u) {
            GadgetBle.INFO -> "info"; GadgetBle.WIFI -> "wifi"; GadgetBle.STATUS -> "status"; GadgetBle.KEY -> "key"
            else -> u.toString()
        }
    }

    private fun TestScope.provisioner(g: FakeGadget, scanner: GadgetScanner = GadgetScanner { flow { emit(target) } }) =
        GadgetProvisioner(backgroundScope, scanner, { g }, { fixedKey })

    @Test fun happyPathMatchesTheIosFlow() = runTest {
        val g = FakeGadget(info = infoJson)
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        val ready = assertIs<Phase.Ready>(p.phase.value)
        assertEquals("8C1E-0123", ready.info.shortPin)
        assertNull(ready.onWifi)
        // read info -> write key -> (status.key ok) -> ready; same order as iOS and the firmware README.
        assertEquals(listOf("connect", "subscribe status", "read info", "write key", "read status"), g.ops)
        assertEquals("""{"key":"${"ab".repeat(32)}","kid":"and-0011aabb"}""", g.written[GadgetBle.KEY])

        assertNull(p.sendWifi("Home", "hunter2hunter2"))
        runCurrent()
        assertEquals("""{"psk":"hunter2hunter2","ssid":"Home"}""", g.written[GadgetBle.WIFI])
        assertEquals("The gadget is joining Wi-Fi…", assertIs<Phase.Joining>(p.phase.value).message)

        g.notifyStatus("""{"state":"connected","ip":"192.0.2.40","port":7878,"key":"ok"}""")
        runCurrent()
        val joined = assertIs<Phase.Joined>(p.phase.value)
        assertEquals("192.0.2.40", joined.host)
        assertEquals(7878, joined.port)
        assertEquals(pin, joined.info.pinSha256)
        assertEquals(fixedKey, joined.key)
        assertTrue(g.closed)

        val store = MemoryStore()
        GadgetProvisioner.saveKey(store, joined.host, joined.key!!)
        assertEquals("and-0011aabb", store.get("gadget.kid.192.0.2.40"))
        assertEquals("ab".repeat(32), store.get("gadget.key.192.0.2.40"))
    }

    @Test fun keyRefusedByTheGadgetStopsBeforeWifi() = runTest {
        val g = FakeGadget(info = infoJson).apply {
            onKey = { it.notifyStatus("""{"state":"idle","port":7878,"key":"keys_full"}""") }
        }
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        val f = assertIs<Phase.Failed>(p.phase.value)
        assertTrue("4 phones" in f.message, f.message)
        assertTrue("write wifi" !in g.ops)
        assertTrue(g.closed)
    }

    @Test fun closedSetupWindowIsExplained() = runTest {
        // The firmware answers BLE_ATT_ERR_WRITE_NOT_PERMITTED (3) outside the button window.
        val g = FakeGadget(info = infoJson).apply { writeError = mapOf(GadgetBle.KEY to GattException("write not permitted", 3)) }
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        assertTrue("setup window is closed" in assertIs<Phase.Failed>(p.phase.value).message)
    }

    @Test fun keyResultIsReadWhenNoNotificationArrives() = runTest {
        // Lost notification: after 5 s the phone reads status, which already holds the key result.
        val g = FakeGadget(info = infoJson).apply { onKey = { it.status = """{"state":"idle","port":7878,"key":"ok"}""" } }
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        assertIs<Phase.RegisteringKey>(p.phase.value)
        advanceTimeBy(5_001)
        runCurrent()
        assertIs<Phase.Ready>(p.phase.value)
    }

    @Test fun wrongWifiPasswordIsReported() = runTest {
        val g = FakeGadget(info = infoJson)
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        p.sendWifi("Home", "wrongpassword")
        runCurrent()
        g.notifyStatus("""{"state":"failed","port":7878,"err":"auth","key":"ok"}""")
        runCurrent()
        assertEquals("Wrong Wi-Fi password", assertIs<Phase.Failed>(p.phase.value).message)
    }

    @Test fun invalidWifiDetailsAreNotSent() = runTest {
        val g = FakeGadget(info = infoJson)
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        assertTrue("8 to 64" in p.sendWifi("Home", "short")!!)
        assertTrue("1 to 32" in p.sendWifi("", "password1")!!)
        assertIs<Phase.Ready>(p.phase.value)
        assertTrue("write wifi" !in g.ops)
    }

    @Test fun joiningTimesOutAfter40Seconds() = runTest {
        val g = FakeGadget(info = infoJson)
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        p.sendWifi("Home", "hunter2hunter2")
        advanceTimeBy(39_000)
        runCurrent()
        assertIs<Phase.Joining>(p.phase.value)
        advanceTimeBy(1_500)
        runCurrent()
        assertTrue("2.4 GHz" in assertIs<Phase.Failed>(p.phase.value).message)
    }

    @Test fun truncatedOrLostStatusNotificationsFallBackToReads() = runTest {
        val g = FakeGadget(info = infoJson)
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        p.sendWifi("Home", "hunter2hunter2")
        runCurrent()
        // Cut at the MTU: the phone reads the whole value instead.
        g.notifyStatus("""{"state":"connected","ip":"192.0.2.40","port":7878,"key":"ok"}""", cutAt = 20)
        runCurrent()
        assertEquals("192.0.2.40", assertIs<Phase.Joined>(p.phase.value).host)

        // Lost entirely: the 3 s poll reads it.
        val g2 = FakeGadget(info = infoJson).apply { onWifi = { it.status = """{"state":"connecting","port":7878}""" } }
        val p2 = provisioner(g2)
        p2.connect(target)
        runCurrent()
        p2.sendWifi("Home", "hunter2hunter2")
        runCurrent()
        g2.status = """{"state":"connected","ip":"192.0.2.41","port":7878}"""
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals("192.0.2.41", assertIs<Phase.Joined>(p2.phase.value).host)
    }

    @Test fun disconnectWhileWaitingForWifiFails() = runTest {
        val g = FakeGadget(info = infoJson)
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        g.flow.tryEmit(GattEvent.Disconnected("window closed"))
        runCurrent()
        assertTrue("disconnected" in assertIs<Phase.Failed>(p.phase.value).message)
    }

    @Test fun firmwareWithoutKeyCharacteristicSkipsTheKey() = runTest {
        val g = FakeGadget(info = infoJson, chars = setOf(GadgetBle.INFO, GadgetBle.WIFI, GadgetBle.STATUS))
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        assertIs<Phase.Ready>(p.phase.value)
        assertTrue("write key" !in g.ops)
        p.sendWifi("Home", "hunter2hunter2")
        runCurrent()
        g.notifyStatus("""{"state":"connected","ip":"192.0.2.40","port":7878}""")
        runCurrent()
        assertNull(assertIs<Phase.Joined>(p.phase.value).key)
    }

    @Test fun wrongFirmwareAndUnreadableInfoFail() = runTest {
        val g = FakeGadget(info = infoJson, chars = setOf(GadgetBle.INFO))
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        assertTrue("does not match" in assertIs<Phase.Failed>(p.phase.value).message)

        val g2 = FakeGadget(info = """{"id":"x","fw":"1","pin_sha256":"short"}""")
        val p2 = provisioner(g2)
        p2.connect(target)
        runCurrent()
        assertTrue("unreadable identity" in assertIs<Phase.Failed>(p2.phase.value).message)
    }

    @Test fun pairingFailureAndConnectTimeout() = runTest {
        val g = FakeGadget(info = infoJson).apply { connectError = GattException("auth failed", 137) }
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        assertTrue("passkey" in assertIs<Phase.Failed>(p.phase.value).message)

        val g2 = FakeGadget(info = infoJson).apply { connectHangs = true }
        val p2 = provisioner(g2)
        p2.connect(target)
        advanceTimeBy(60_001)
        runCurrent()
        assertTrue("did not answer" in assertIs<Phase.Failed>(p2.phase.value).message)
    }

    @Test fun alreadyOnWifiCanBeUsedAsIs() = runTest {
        val g = FakeGadget(info = infoJson, status = """{"state":"connected","ip":"192.0.2.40","port":7878}""").apply {
            onKey = { it.notifyStatus("""{"state":"connected","ip":"192.0.2.40","port":7878,"key":"ok"}""") }
        }
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        val ready = assertIs<Phase.Ready>(p.phase.value)
        assertEquals("192.0.2.40", ready.onWifi?.ip)
        p.useCurrentWifi()
        assertEquals("192.0.2.40", assertIs<Phase.Joined>(p.phase.value).host)
        assertTrue("write wifi" !in g.ops)
    }

    @Test fun scanning() = runTest {
        val g = FakeGadget(info = infoJson)
        val two = GadgetScanner {
            flow {
                emit(FoundGadget("11", "RemoteTV-aaaaaa", -80))
                emit(FoundGadget("22", "RemoteTV-bbbbbb", -40))
                emit(FoundGadget("11", "RemoteTV-aaaaaa", -30))   // same gadget, stronger: updated, not duplicated
                awaitCancellation()
            }
        }
        val p = provisioner(g, two)
        p.startScan()
        runCurrent()
        assertEquals(listOf("11", "22"), p.found.value.map { it.address })
        assertEquals(Phase.Scanning(active = true), p.phase.value)
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(Phase.Scanning(active = false), p.phase.value)   // list stays for a tap

        val none = provisioner(g, GadgetScanner { flow { awaitCancellation() } })
        none.startScan()
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(GadgetProvisioner.NOT_FOUND, assertIs<Phase.Failed>(none.phase.value).message)

        val off = provisioner(g, GadgetScanner { flow { throw BleUnavailable("Turn on Bluetooth to set up the gadget.") } })
        off.startScan()
        runCurrent()
        assertEquals("Turn on Bluetooth to set up the gadget.", assertIs<Phase.Unavailable>(off.phase.value).message)
    }

    @Test fun resetCancelsAndCloses() = runTest {
        val g = FakeGadget(info = infoJson).apply { connectHangs = true }
        val p = provisioner(g)
        p.connect(target)
        runCurrent()
        p.reset()
        runCurrent()
        assertEquals(Phase.Idle, p.phase.value)
        assertTrue(g.closed)
        advanceTimeBy(70_000)
        runCurrent()
        assertEquals(Phase.Idle, p.phase.value)   // the cancelled session doesn't fail later
    }
}
