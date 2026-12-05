package app.remotetv.android

import app.remotetv.android.ui.aiComputerStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PowerModeLabelsTest {
    @Test fun everyAiStateHasAPlainLine() {
        // TvSnapshot.ai values (shared AiWake.STATES + unreachable + none).
        for (s in listOf("off", "starting", "ready", "failed", "unreachable", "none"))
            assertTrue(aiComputerStatus(s) != s || s == "ready", s)
        assertTrue("Tailscale" in aiComputerStatus("unreachable"))
        assertEquals("something new", aiComputerStatus("something new"))
    }
}
