package app.remotetv.android

import app.remotetv.android.ai.JsonPrompt
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ai.ToolSchema
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsonPromptTest {
    private fun req(repair: String? = null) = ModelRequest(
        system = "SYSTEM RULES", user = "<request>open netflix</request>", tools = ToolSchema.toolSpecs(),
        toolsJson = ToolSchema.toolsJson(), repairError = repair, timeoutMs = 1000,
    )

    @Test fun systemCarriesCompactSignaturesForEveryTool() {
        val s = JsonPrompt.system(req())
        assertTrue(s.startsWith("SYSTEM RULES"))
        ToolSchema.TOOL_NAMES.forEach { assertTrue(s.contains("- $it("), "missing $it") }
        assertTrue(s.contains("- set_volume(level: integer 0..100)"), s)
        assertTrue(s.contains("- power(state: \"on\"|\"off\")"), s)
        assertTrue(s.contains("- mute(on: boolean | \"toggle\")"), s)
        assertTrue(s.contains("repeat: integer 1..20 or null"), s)
        assertTrue(s.contains("direction: \"up\"|\"down\" or null"), s)
        assertTrue(s.contains("content: null"), s)
        assertTrue(s.contains("""{"calls":[{"name":"<tool name>","args":{<arguments>}}]}"""))
        assertFalse(s.contains("\"additionalProperties\""), "full JSON Schema must not be inlined")
    }

    @Test fun promptFitsSmallOnDeviceWindows() {
        // ~4 chars/token: the tool block + format must stay well under 4096 tokens with room for state + apps.
        val fixed = JsonPrompt.system(req()).length - "SYSTEM RULES".length
        assertTrue(fixed < 4500, "tool block is $fixed chars")
        assertTrue(fixed < ToolSchema.toolsJson().length, "compact form should be smaller than the schemas")
    }

    @Test fun stripsTheSharedFullSchemaInstructions() {
        val shared = ModelRequest(
            system = "SYSTEM RULES\n" + ToolSchema.jsonOutputInstructions(), user = "u", tools = ToolSchema.toolSpecs(),
            toolsJson = ToolSchema.toolsJson(), repairError = null, timeoutMs = 1000,
        )
        val s = JsonPrompt.system(shared)
        assertTrue(s.startsWith("SYSTEM RULES\n\nTools"), s.take(80))
        assertFalse(s.contains(ToolSchema.toolsJson()), "full schema must be stripped")
        assertTrue(s.length < 4500 + "SYSTEM RULES".length, "system is ${s.length} chars")
    }

    @Test fun repairTurnExplainsTheRejection() {
        assertFalse(JsonPrompt.user(req()).contains("rejected"))
        val u = JsonPrompt.user(req("unknown app 'Netflx'"))
        assertTrue(u.contains("<request>open netflix</request>"))
        assertTrue(u.contains("unknown app 'Netflx'"))
        assertEquals(JsonPrompt.system(req()) + "\n\n" + JsonPrompt.user(req()), JsonPrompt.combined(req()))
    }
}
