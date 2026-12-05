package app.remotetv.android.ai

import app.remotetv.shared.LocalModel
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ai.Prompt
import app.remotetv.shared.ai.ToolSchema

/**
 * One fixed request straight to a model, outside the brain's 8 s planning cap, to see whether the
 * model works on this phone and how fast (v4 6.10 provider gate: median model stage <= 1.0 s).
 * Nothing is sent to the TV.
 */
object ModelSelfTest {
    const val UTTERANCE = "make it a lot quieter, the neighbours are asleep"

    fun request(timeoutMs: Long = 120_000): ModelRequest = ModelRequest(
        system = Prompt.SYSTEM_PROMPT + "\n" + ToolSchema.jsonOutputInstructions(),
        user = "<tv_data>\n" +
            """{"state":{"power":"on","volume":30,"muted":false,"foreground_app":"unknown","input":"unknown"},""" +
            """"apps":[{"id":"3201907018807","name":"Netflix"},{"id":"111299001912","name":"YouTube"}],""" +
            """"inputs":["HDMI1","HDMI2"],"paths":[],"macros":[]}""" +
            "\n</tv_data>\n<request>\n$UTTERANCE\n</request>",
        tools = ToolSchema.toolSpecs(),
        toolsJson = ToolSchema.toolsJson(),
        repairError = null,
        timeoutMs = timeoutMs,
    )

    suspend fun run(model: LocalModel): String {
        if (!model.isAvailable()) return "${model.name}: not available"
        val t0 = System.nanoTime()
        return try {
            val reply = model.complete(request())
            val ms = (System.nanoTime() - t0) / 1_000_000
            val body = reply.text.ifBlank { reply.calls.joinToString { "${it.name}(${it.argsJson})" } }.trim()
            "${model.name}: ${ms} ms\n${body.take(400)}"
        } catch (e: Exception) {
            "${model.name}: failed after ${(System.nanoTime() - t0) / 1_000_000} ms: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}
