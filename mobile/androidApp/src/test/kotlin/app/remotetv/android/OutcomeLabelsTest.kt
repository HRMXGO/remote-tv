package app.remotetv.android

import app.remotetv.android.ui.OutcomeLabels
import app.remotetv.shared.Outcome
import app.remotetv.shared.Status
import app.remotetv.shared.StepOutcome
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutcomeLabelsTest {
    private fun o(source: String, input: String, status: Status, steps: List<StepOutcome> = emptyList(), tier: String? = null) =
        Outcome(id = "x", source = source, input = input, status = status, channel = null, detail = "", tier = tier, steps = steps)

    @Test fun doneOnlyWhenVerified() {
        assertEquals("Done", OutcomeLabels.label(o("nl", "open netflix", Status.VERIFIED)))
        assertEquals("Sent", OutcomeLabels.label(o("nl", "channel up", Status.SENT_UNVERIFIED)))
        assertEquals("Failed", OutcomeLabels.label(o("nl", "x", Status.FAILED)))
        assertEquals("Needs your OK", OutcomeLabels.label(o("nl", "x", Status.NEEDS_CONFIRMATION)))
    }

    @Test fun togglesReadToggled() {
        assertEquals("Toggled", OutcomeLabels.label(o("key", "mute", Status.SENT_UNVERIFIED)))
        val step = StepOutcome(1, "mute", JsonObject(mapOf("on" to JsonPrimitive("toggle"))), Status.SENT_UNVERIFIED, "samsung_ws", "")
        assertEquals("Toggled", OutcomeLabels.label(o("nl", "mute", Status.SENT_UNVERIFIED, listOf(step))))
    }

    @Test fun didntWorkOfferedOnUnverified() {
        assertTrue(OutcomeLabels.offerDidntWork(o("nl", "x", Status.SENT_UNVERIFIED)))
        assertFalse(OutcomeLabels.offerDidntWork(o("nl", "x", Status.VERIFIED)))
    }

    @Test fun successfulButtonPressesStayOutOfTheFeed() {
        assertFalse(OutcomeLabels.showInFeed(o("key", "up", Status.SENT_UNVERIFIED)))
        assertTrue(OutcomeLabels.showInFeed(o("key", "up", Status.FAILED)))
        assertTrue(OutcomeLabels.showInFeed(o("nl", "volume 20", Status.VERIFIED)))
        assertTrue(OutcomeLabels.showInFeed(o("tool", "launch_app", Status.VERIFIED)))
    }

    @Test fun tierLabels() {
        assertEquals("fast path", OutcomeLabels.tierLabel(o("nl", "x", Status.VERIFIED, tier = "tier1")))
        assertEquals("gemini-nano", OutcomeLabels.tierLabel(o("nl", "x", Status.VERIFIED, tier = "gemini-nano")))
    }
}
