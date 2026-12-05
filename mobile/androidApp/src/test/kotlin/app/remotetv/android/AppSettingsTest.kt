package app.remotetv.android

import app.remotetv.android.brain.AppSettings
import app.remotetv.shared.InputPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppSettingsTest {
    @Test fun parsesInputs() {
        assertEquals(
            listOf(InputPort("HDMI1", "PlayStation"), InputPort("HDMI2", "Apple TV"), InputPort("HDMI3", null)),
            AppSettings.parseInputs("hdmi 1=PlayStation, HDMI2 = Apple TV\nHDMI3"),
        )
        assertEquals(emptyList(), AppSettings.parseInputs("  "))
    }

    @Test fun normalizesPins() {
        assertEquals("abcd01ef", AppSettings.normalizePin("AB:CD:01:EF"))
        assertEquals("abcd01ef", AppSettings.normalizePin("sha256/abcd01ef"))
    }

    @Test fun mapsToBrainConfig() {
        val c = AppSettings(tvHost = " 192.168.1.20 ", tvMac = "", gadgetHost = "", gadgetPin = "AA:BB",
            inputs = "HDMI1=Switch", tvTls = false, tvWsPort = 18001).toBrainConfig()
        assertEquals("192.168.1.20", c.tvHost)
        assertNull(c.tvMac)
        assertNull(c.gadgetHost)
        assertEquals("aabb", c.gadgetPinSha256)
        assertEquals(listOf(InputPort("HDMI1", "Switch")), c.inputs)
        assertEquals(false, c.tvTls)
        assertEquals(18001, c.tvWsPort)
        assertEquals("Remote TV (Android)", c.tvName)
    }
}
