package app.remotetv.android

import app.remotetv.android.gadget.GadgetAuth
import app.remotetv.android.gadget.GadgetBle
import app.remotetv.android.gadget.GadgetClientKey
import app.remotetv.android.gadget.GadgetCodec
import app.remotetv.android.gadget.GadgetStatus
import app.remotetv.android.gadget.WifiCredentials
import java.security.SecureRandom
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Payloads of the gadget's BLE provisioning service. Expected bytes match the iOS app
 * (GadgetBLEProtocol.swift: sorted keys) and the firmware's parser (prov.cpp); the firmware's own
 * `info_json` / `status_json` output is decoded below.
 */
class GadgetBleProtocolTest {
    private val pin = "8c1e" + "0123456789abcdef".repeat(3) + "89abcdef0123"

    @Test fun uuidsMatchFirmwareAndIos() {
        assertEquals(UUID.fromString("8f2e0001-2a8c-4c1e-9d5a-72656d6f7465"), GadgetBle.SERVICE)
        assertEquals(listOf("0002", "0003", "0004", "0005"),
            listOf(GadgetBle.INFO, GadgetBle.WIFI, GadgetBle.STATUS, GadgetBle.KEY).map { it.toString().substring(4, 8) })
        assertTrue(listOf(GadgetBle.INFO, GadgetBle.WIFI, GadgetBle.STATUS, GadgetBle.KEY)
            .all { it.toString().uppercase().endsWith("-2A8C-4C1E-9D5A-72656D6F7465") })
        assertEquals("gadget.kid.192.0.2.40", GadgetBle.storeKidKey("192.0.2.40"))
        assertEquals("gadget.key.192.0.2.40", GadgetBle.storeKeyKey("192.0.2.40"))
    }

    @Test fun decodesFirmwareInfo() {
        // Exactly what prov.cpp info_json() writes (ArduinoJson, insertion order).
        val json = """{"id":"rtvg-3f2a9c","fw":"0.1.0","proto":[1],"caps":{"kbd":true,"consumer":true,"mouse":true,""" +
            """"ir_tx":true,"cec":false,"wol":true},"pin_sha256":"${pin.uppercase()}","port":7878,"keys":0}"""
        val info = GadgetCodec.decodeInfo(json.toByteArray())
        assertEquals("rtvg-3f2a9c", info.id)
        assertEquals("0.1.0", info.fw)
        assertEquals(listOf(1), info.proto)
        assertEquals(true, info.caps["wol"])
        assertEquals(false, info.caps["cec"])
        assertEquals(pin, info.pinSha256)                    // normalised to lowercase
        assertEquals(7878, info.port)
        assertEquals(0, info.keys)
        assertEquals("8C1E-0123", info.shortPin)
    }

    @Test fun infoIgnoresUnknownFieldsAndRejectsBadPins() {
        val ok = GadgetCodec.decodeInfo("""{"id":"x","fw":"9","pin_sha256":"$pin","future":{"a":1}}""".toByteArray())
        assertEquals(7878, ok.port)
        assertFailsWith<GadgetCodec.Unreadable> { GadgetCodec.decodeInfo("""{"id":"x","fw":"9","pin_sha256":"abcd"}""".toByteArray()) }
        assertFailsWith<GadgetCodec.Unreadable> { GadgetCodec.decodeInfo("""{"id":"x","fw":"9"}""".toByteArray()) }
        assertFailsWith<GadgetCodec.Unreadable> { GadgetCodec.decodeInfo("not json".toByteArray()) }
        assertEquals(pin, GadgetCodec.normalizePin(pin.chunked(2).joinToString(":").uppercase()))
        assertEquals(pin, GadgetCodec.normalizePin("sha256/$pin"))
    }

    @Test fun encodesWifiLikeIos() {
        assertEquals("""{"psk":"hunter2hunter2","ssid":"Home"}""", String(WifiCredentials("Home", "hunter2hunter2").encode()))
        // Quotes, backslashes and UTF-8 survive (ArduinoJson unescapes them on the gadget).
        assertEquals("""{"psk":"pa\"ss\\wörd","ssid":"Café 2.4"}""", String(WifiCredentials("Café 2.4", "pa\"ss\\wörd").encode()))
        assertEquals("""{"psk":"","ssid":"Open"}""", String(WifiCredentials("Open", "").encode()))   // open network
    }

    @Test fun wifiLimitsMatchFirmware() {
        assertEquals(WifiCredentials.Problem.SSID_LENGTH, WifiCredentials("", "password1").problem())
        assertEquals(WifiCredentials.Problem.SSID_LENGTH, WifiCredentials("x".repeat(33), "password1").problem())
        assertNull(WifiCredentials("x".repeat(32), "password1").problem())
        // 32 *bytes*: 11 three-byte characters are 33 bytes.
        assertEquals(WifiCredentials.Problem.SSID_LENGTH, WifiCredentials("€".repeat(11), "password1").problem())
        assertEquals(WifiCredentials.Problem.PSK_LENGTH, WifiCredentials("Home", "1234567").problem())
        assertEquals(WifiCredentials.Problem.PSK_LENGTH, WifiCredentials("Home", "p".repeat(65)).problem())
        assertNull(WifiCredentials("Home", "p".repeat(64)).problem())
        // A full-length SSID and PSK of quotes escapes to more than the 180-byte write limit.
        assertEquals(WifiCredentials.Problem.TOO_LARGE, WifiCredentials("\"".repeat(32), "\"".repeat(64)).problem())
        assertFailsWith<WifiCredentials.Invalid> { WifiCredentials("", "").encode() }
        assertFalse(WifiCredentials("Home", "secret-password").toString().contains("secret"))
    }

    @Test fun decodesFirmwareStatus() {
        // status_json() omits empty ip / err / key.
        val idle = GadgetCodec.decodeStatus("""{"state":"idle","port":7878}""".toByteArray())!!
        assertEquals("idle", idle.state)
        assertNull(idle.key)
        assertFalse(idle.isConnected)
        val up = GadgetCodec.decodeStatus("""{"state":"connected","ip":"192.0.2.40","port":7878,"key":"ok"}""".toByteArray())!!
        assertTrue(up.isConnected)
        assertEquals("The gadget is on Wi-Fi at 192.0.2.40", up.userMessage)
        val bad = GadgetCodec.decodeStatus("""{"state":"failed","port":7878,"err":"auth"}""".toByteArray())!!
        assertTrue(bad.isFailed)
        assertEquals("Wrong Wi-Fi password", bad.userMessage)
        assertEquals("Network not found (the gadget needs 2.4 GHz Wi-Fi)", bad.copy(err = "no_ap").userMessage)
        assertEquals("Wi-Fi setup failed (weird)", bad.copy(err = "weird").userMessage)
        // A notification cut at the default 23-byte MTU (20 bytes of value) does not parse.
        assertNull(GadgetCodec.decodeStatus("""{"state":"connected",""".toByteArray().copyOf(20)))
        // "connected" without an address is not usable.
        assertFalse(GadgetStatus(state = "connected").isConnected)
    }

    @Test fun clientKeyFormatMatchesFirmware() {
        val k = GadgetClientKey.generate(SecureRandom())
        assertTrue(Regex("and-[0-9a-f]{8}").matches(k.kid))               // keystore.h: 1..16 of [A-Za-z0-9._-]
        assertTrue(Regex("[0-9a-f]{64}").matches(k.key))
        val fixed = GadgetClientKey("and-0011aabb", "00".repeat(32))
        assertEquals("""{"key":"${"00".repeat(32)}","kid":"and-0011aabb"}""", String(fixed.encode()))
        assertFalse(fixed.toString().contains("00".repeat(32)))
        assertFailsWith<IllegalArgumentException> { GadgetClientKey("bad kid!", "00".repeat(32)) }
        assertFailsWith<IllegalArgumentException> { GadgetClientKey("x".repeat(17), "00".repeat(32)) }
        assertFailsWith<IllegalArgumentException> { GadgetClientKey("ok", "AB".repeat(32)) }  // lowercase only
        assertEquals(GadgetStatus.keyErrorMessage("keys_full").contains("4 phones"), true)
    }

    @Test fun helloAuthMatchesPythonAndIos() {
        val key = (0 until 32).joinToString("") { "%02x".format(it) }
        // python3 -c "import hmac,hashlib;print(hmac.new(bytes(range(32)),b'rtv-exec-hello-v1|p1|00112233445566778899',hashlib.sha256).hexdigest())"
        assertEquals("12221483642b025922e5d6a2fb0853eb8e6d0068ea04d821ce6ac9655ec175f6",
            GadgetAuth.helloAuth(key, "p1", "00112233445566778899"))
        // The vector the ios lane checked in Swift (NOTES.md).
        assertEquals("573ffc09420ebd989e961b8428db215ab08e4eb61fda6daadcee8dd1d572785f",
            GadgetAuth.helloAuth(key, "ios-test", "n1"))
        assertNull(GadgetAuth.helloAuth("abcd", "p1", "n"))
        assertNull(GadgetAuth.helloAuth("zz".repeat(32), "p1", "n"))
    }
}
