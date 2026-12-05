package app.remotetv.shared.ai

import app.remotetv.shared.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ValidateParityTest {
    @Test
    fun validateAndRiskMatchPython() {
        val lines = Oracle.of("validate")
        val bad = mutableListOf<String>()
        var okCount = 0; var errCount = 0
        for (l in lines) {
            val text = l["text"]!!.jsonPrimitive.content
            val calls = (l["calls"] as JsonArray).map { val o = it.jsonObject; ToolCall(o["name"]!!.jsonPrimitive.content, o["args"]!!.jsonObject) }
            val ctx = PlanContext(apps = Oracle.catalogFor(l),
                paths = Oracle.PATHS.associateBy { it.name },
                macros = (Oracle.MACROS + Oracle.extraMacros(l)).associateBy { it.name })
            val state = Oracle.stateOf(l["state"]?.jsonObject)
            val expOk = l["ok"]!!.jsonPrimitive.boolean
            val got: String = try {
                val out = Validator.validatePlan(calls, ctx)
                val v = Risk.assess(out, text, state, ctx)
                val outJson = out.map { JsonObject(mapOf("name" to JsonPrimitive(it.name), "args" to it.args)) }
                if (!expOk) "kotlin ok, python error ${l["error"]}"
                else if (outJson != (l["out"] as JsonArray).map { it.jsonObject }) "out differs: $outJson vs ${l["out"]}"
                else if (v.action != l["risk"]!!.jsonPrimitive.content) "risk ${v.action} vs ${l["risk"]}"
                else if (v.reasons != (l["reasons"] as JsonArray).map { it.jsonPrimitive.content }) "reasons ${v.reasons} vs ${l["reasons"]}"
                else "".also { okCount++ }
            } catch (e: ValidationError) {
                if (expOk) "kotlin error '${e.message}', python ok"
                else if (e.message != l["error"]!!.jsonPrimitive.content) "message '${e.message}' vs '${l["error"]!!.jsonPrimitive.content}'"
                else "".also { errCount++ }
            }
            if (got.isNotEmpty()) bad.add("${l["id"]!!.jsonPrimitive.content} '$text' ${l["calls"]}: $got")
        }
        println("VALIDATE/RISK PARITY: ${lines.size - bad.size}/${lines.size} identical ($okCount valid plans incl. risk verdict, $errCount rejections incl. message)")
        bad.take(30).forEach { println("  MISMATCH $it") }
        assertTrue(lines.size > 500)
        assertEquals(0, bad.size, bad.firstOrNull())
    }
}
