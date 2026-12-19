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
        assertNull(c.powerModelUrl)
        assertNull(c.aiWakeUrl)
    }

    @Test fun powerModeMapsBothUrls() {
        val on = AppSettings(powerMode = true, powerModelUrl = " http://192.0.2.7:8000/v1/ ", aiWakeUrl = "http://192.0.2.7:8090/")
            .toBrainConfig()
        assertEquals("http://192.0.2.7:8000/v1", on.powerModelUrl)
        assertEquals("http://192.0.2.7:8090", on.aiWakeUrl)
        // A model server typed without its path gets vLLM's /v1; no AI manager = the model is always on.
        val bare = AppSettings(powerMode = true, powerModelUrl = "http://192.0.2.7:8000").toBrainConfig()
        assertEquals("http://192.0.2.7:8000/v1", bare.powerModelUrl)
        assertNull(bare.aiWakeUrl)
    }

    @Test fun powerModeOffOrInvalidLeavesTheChainOnDevice() {
        // Off keeps the addresses but sends nothing to them.
        val off = AppSettings(powerMode = false, powerModelUrl = "http://192.0.2.7:8000/v1", aiWakeUrl = "http://192.0.2.7:8090")
        assertNull(off.toBrainConfig().powerModelUrl)
        assertNull(off.toBrainConfig().aiWakeUrl)
        // No usable model server: the AI manager isn't woken either (it would start a model nothing uses).
        for (bad in listOf("", "192.0.2.7:8000", "ftp://192.0.2.7/v1", "http://", "http://192.0.2.7:8000/v1?x=1")) {
            val c = AppSettings(powerMode = true, powerModelUrl = bad, aiWakeUrl = "http://192.0.2.7:8090").toBrainConfig()
            assertNull(c.powerModelUrl, bad)
            assertNull(c.aiWakeUrl, bad)
        }
    }

    @Test fun normalizesUrls() {
        assertEquals("https://spark.tail1234.ts.net/v1", AppSettings.normalizeUrl("https://spark.tail1234.ts.net/v1/"))
        assertEquals("http://192.0.2.7:8090", AppSettings.normalizeUrl(" http://192.0.2.7:8090 "))
        assertNull(AppSettings.normalizeUrl("not a url"))
        assertNull(AppSettings.normalizeUrl("http://user:pw@192.0.2.7:8090"))
    }

    @Test fun resolvedTvMacNeverCarriesStaleMacOntoNewHost() {
        // Same host with no discovered MAC keeps current MAC.
        assertEquals("AA:BB:CC:DD:EE:01", AppSettings.resolvedTvMac("192.0.2.10", "AA:BB:CC:DD:EE:01", "192.0.2.10", null))
        // Different host with no discovered MAC clears MAC instead of copying TV A's MAC.
        assertNull(AppSettings.resolvedTvMac("192.0.2.10", "AA:BB:CC:DD:EE:01", "192.0.2.20", null))
        // Different host with its own MAC uses the new MAC.
        assertEquals("AA:BB:CC:DD:EE:02", AppSettings.resolvedTvMac("192.0.2.10", "AA:BB:CC:DD:EE:01", "192.0.2.20", "AA:BB:CC:DD:EE:02"))
    }
}
