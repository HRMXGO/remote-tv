package app.remotetv.android

import app.remotetv.android.brain.AppSettings
import app.remotetv.android.ui.ButtonLogic
import app.remotetv.android.ui.RemoteSurface
import app.remotetv.shared.InputPort
import app.remotetv.shared.LinkState
import app.remotetv.shared.TvSnapshot
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Found on the real TV (2020 TU7000) from the emulator, 2026-12-05. */
class ButtonLogicTest {
    @Test fun powerFollowsTheShownState() {
        assertEquals(false, ButtonLogic.powerTarget("on"))       // on -> turn off (was: "TV is already on")
        assertEquals(false, ButtonLogic.powerTarget("art"))
        assertEquals(true, ButtonLogic.powerTarget("standby"))
        assertEquals(true, ButtonLogic.powerTarget("off"))
        assertNull(ButtonLogic.powerTarget(null))                // unknown -> ask the owner
    }

    @Test fun muteIsExplicitWhenKnown() {
        assertEquals(JsonPrimitive(true), ButtonLogic.muteArg(false))
        assertEquals(JsonPrimitive(false), ButtonLogic.muteArg(true))
        assertEquals(JsonPrimitive("toggle"), ButtonLogic.muteArg(null))
    }

    @Test fun volumeSurvivesOneMissedPollWhileLinked() {
        val linked = TvSnapshot(power = "on", volume = 35, tv = LinkState.CONNECTED)
        assertEquals(35, ButtonLogic.shownVolume(null, linked))
        // One slow poll: power "standby"/weak, volume null, link still up -> keep the slider at 35.
        assertEquals(35, ButtonLogic.shownVolume(35, linked.copy(power = "standby", volume = null)))
        assertEquals(36, ButtonLogic.shownVolume(35, linked.copy(volume = 36)))
        // Link gone: no slider.
        assertNull(ButtonLogic.shownVolume(35, linked.copy(volume = null, tv = LinkState.UNREACHABLE)))
    }

    @Test fun typesLiveOnlyWithTheGadgetKeyboard() {
        // The TV's own keyboard commits the first string it gets and closes (real TV, 2026-12-05),
        // so typing "l" would close the search box: send once on Submit instead.
        assertFalse(ButtonLogic.typesLive("network_text"))
        assertFalse(ButtonLogic.typesLive(null))                // session not open yet
        assertTrue(ButtonLogic.typesLive("hid_typing"))
    }

    @Test fun untypableCharactersAreNamed() {
        assertEquals("", ButtonLogic.untypable("café", "any"))
        assertEquals("é", ButtonLogic.untypable("café", "abcdef"))
    }

    @Test fun inputsRejectUnknownPorts() {
        // "volume 15" typed into the inputs field created an input "VOLUME15".
        assertEquals(listOf("VOLUME15"), AppSettings.invalidInputs("volume 15 "))
        assertEquals(emptyList(), AppSettings.parseInputs("volume 15 "))
        assertEquals(listOf(InputPort("HDMI1", "PlayStation"), InputPort("TV", "Antenna")),
            AppSettings.parseInputs("HDMI1=PlayStation, bogus, tv=Antenna"))
        assertEquals(listOf("BOGUS"), AppSettings.invalidInputs("HDMI1=PlayStation, bogus, tv=Antenna"))
        assertTrue(AppSettings.isKnownPort("HDMI4"))
        assertFalse(AppSettings.isKnownPort("HDMI"))
        assertFalse(AppSettings.isKnownPort("HDMI10"))
    }

    @Test fun remoteSurfaceGatesFullControlsOnAuthenticatedConnection() {
        val host = "192.0.2.10"
        // First-time setup (no saved host or ABSENT link).
        assertEquals(RemoteSurface.SETUP, ButtonLogic.remoteSurface(null, LinkState.ABSENT))
        assertEquals(RemoteSurface.SETUP, ButtonLogic.remoteSurface("  ", LinkState.CONNECTING))
        assertEquals(RemoteSurface.SETUP, ButtonLogic.remoteSurface(host, LinkState.ABSENT))

        // Startup (CONNECTING) and drop/offline (UNREACHABLE, incl. mapped DEGRADED) -> lightweight power action.
        assertEquals(RemoteSurface.POWER_READY, ButtonLogic.remoteSurface(host, LinkState.CONNECTING))
        assertEquals(RemoteSurface.POWER_READY, ButtonLogic.remoteSurface(host, LinkState.UNREACHABLE))

        // Genuine pairing or refusal error -> explicit user action surface.
        assertEquals(RemoteSurface.NEEDS_ACTION, ButtonLogic.remoteSurface(host, LinkState.NEEDS_PAIRING))
        assertEquals(RemoteSurface.NEEDS_ACTION, ButtonLogic.remoteSurface(host, LinkState.DENIED))

        // Only active authenticated CONNECTED renders the full remote.
        assertEquals(RemoteSurface.FULL_REMOTE, ButtonLogic.remoteSurface(host, LinkState.CONNECTED))

        // Host change back to connecting/unpaired immediately leaves FULL_REMOTE.
        assertEquals(RemoteSurface.POWER_READY, ButtonLogic.remoteSurface("192.0.2.20", LinkState.CONNECTING))
        assertEquals(RemoteSurface.NEEDS_ACTION, ButtonLogic.remoteSurface("192.0.2.20", LinkState.NEEDS_PAIRING))
    }

    @Test fun powerActionIssuesSafeOnWhenDisconnectedOrUnknownAndOffOnlyWhenConnectedOn() {
        // Disconnected states always issue explicit ON, even with stale "on"/"art" power.
        for (link in listOf(LinkState.ABSENT, LinkState.CONNECTING, LinkState.UNREACHABLE, LinkState.NEEDS_PAIRING, LinkState.DENIED)) {
            for (p in listOf(null, "standby", "off", "on", "art")) {
                assertTrue(ButtonLogic.powerAction(link, p), "link=$link power=$p must issue ON")
            }
        }
        // Connected: on/art -> OFF; standby/off/unknown -> safe ON without dialog.
        assertFalse(ButtonLogic.powerAction(LinkState.CONNECTED, "on"))
        assertFalse(ButtonLogic.powerAction(LinkState.CONNECTED, "art"))
        assertTrue(ButtonLogic.powerAction(LinkState.CONNECTED, "standby"))
        assertTrue(ButtonLogic.powerAction(LinkState.CONNECTED, "off"))
        assertTrue(ButtonLogic.powerAction(LinkState.CONNECTED, null))
    }

    @Test fun commandAndTileDispatchGateOnAuthenticatedLinkAndCurrentHost() {
        for (link in LinkState.entries) {
            assertEquals(link == LinkState.CONNECTED, ButtonLogic.canDispatchRemoteCommand(link))
        }
        // Tile click allowed only when connected and configured host matches the rendered host.
        assertTrue(ButtonLogic.canDispatchTileClick(LinkState.CONNECTED, "192.0.2.10", "192.0.2.10"))
        assertTrue(ButtonLogic.canDispatchTileClick(LinkState.CONNECTED, " 192.0.2.10 ", "192.0.2.10"))
        assertFalse(ButtonLogic.canDispatchTileClick(LinkState.UNREACHABLE, "192.0.2.10", "192.0.2.10"))
        assertFalse(ButtonLogic.canDispatchTileClick(LinkState.CONNECTING, "192.0.2.10", "192.0.2.10"))
        assertFalse(ButtonLogic.canDispatchTileClick(LinkState.NEEDS_PAIRING, "192.0.2.10", "192.0.2.10"))
        assertFalse(ButtonLogic.canDispatchTileClick(LinkState.DENIED, "192.0.2.10", "192.0.2.10"))
        // Host changed between tile render and click -> stale click dropped.
        assertFalse(ButtonLogic.canDispatchTileClick(LinkState.CONNECTED, "192.0.2.10", "192.0.2.20"))
        assertFalse(ButtonLogic.canDispatchTileClick(LinkState.CONNECTED, null, "192.0.2.20"))
        assertFalse(ButtonLogic.canDispatchTileClick(LinkState.CONNECTED, "192.0.2.10", ""))
    }
}
