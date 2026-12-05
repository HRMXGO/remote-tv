package app.remotetv.android

import app.remotetv.android.brain.AppSettings
import app.remotetv.android.ui.ButtonLogic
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
}
