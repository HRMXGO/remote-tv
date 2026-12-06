package app.remotetv.android

import app.remotetv.android.discovery.FoundTv
import app.remotetv.android.discovery.TvDiscovery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvDiscoveryTest {
    @Test fun parsesSamsungSsdpAnswer() {
        val r = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: http://192.168.1.44:7676/smp_15_\r\n" +
            "SERVER: SHP, UPnP/1.0, Samsung UPnP SDK/1.0\r\nST: urn:samsung.com:device:RemoteControlReceiver:1\r\n\r\n"
        assertEquals("192.168.1.44", TvDiscovery.parseSsdp(r))
    }

    @Test fun ignoresOtherDevices() {
        val r = "HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.2:80/desc.xml\r\nSERVER: Linux UPnP/1.0 Sonos\r\nST: upnp:rootdevice\r\n\r\n"
        assertNull(TvDiscovery.parseSsdp(r))
    }

    @Test fun mSearchTargetsSamsung() {
        val m = TvDiscovery.mSearch(TvDiscovery.ST_SAMSUNG)
        assertTrue(m.startsWith("M-SEARCH * HTTP/1.1\r\n"))
        assertTrue(m.contains("ST: urn:samsung.com:device:RemoteControlReceiver:1\r\n"))
        assertTrue(m.endsWith("\r\n\r\n"))
    }

    @Test fun findsATvThatAnswersOnlyDialAndMediaRenderer() {
        // What a 2020 TU7000 sends back (2026-12-05); it ignores ST_SAMSUNG.
        val dial = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\n" +
            "LOCATION: http://192.0.2.10:7678/nservice/\r\nSERVER: Samsung-Linux/4.1, UPnP/1.0, Samsung_UPnP_SDK/1.0\r\n" +
            "ST: urn:dial-multiscreen-org:service:dial:1\r\nUSN: uuid:0000::urn:dial-multiscreen-org:service:dial:1\r\n\r\n"
        assertEquals("192.0.2.10", TvDiscovery.parseSsdp(dial))
        val targets = TvDiscovery.SEARCH_TARGETS
        assertTrue(TvDiscovery.ST_DIAL in targets && TvDiscovery.ST_RENDERER in targets && TvDiscovery.ST_SAMSUNG in targets)
    }

    @Test fun keepsTheHostsThatNamedATv() {
        val tv = FoundTv("192.0.2.10", "[TV] Living Room", "UN65TU7000", null)
        val soundbar = FoundTv("192.0.2.11")
        assertEquals(listOf(tv), TvDiscovery.keepTvs(listOf(soundbar, tv)))
        assertEquals(listOf(soundbar), TvDiscovery.keepTvs(listOf(soundbar)))   // none named: show what answered
    }

    @Test fun parsesDeviceInfo() {
        val body = """{"device":{"name":"[TV] Living Room","modelName":"QN65Q80C","wifiMac":"02:00:5E:10:00:01","PowerState":"on"},
            "name":"[TV] Living Room","type":"Samsung SmartTV"}"""
        assertEquals(FoundTv("10.0.0.5", "[TV] Living Room", "QN65Q80C", "02:00:5E:10:00:01"),
            TvDiscovery.parseDeviceInfo("10.0.0.5", body))
        assertEquals(FoundTv("10.0.0.5"), TvDiscovery.parseDeviceInfo("10.0.0.5", "not json"))
    }
}
