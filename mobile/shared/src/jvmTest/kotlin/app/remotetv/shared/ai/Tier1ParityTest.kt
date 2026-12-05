package app.remotetv.shared.ai

import app.remotetv.shared.core.Tier1
import app.remotetv.shared.core.Tier1Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Tier1ParityTest {
    private fun map(o: JsonObject, k: String) = o[k]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }

    private val ctxs: Map<String, Tier1Context> by lazy {
        Oracle.of("ctx").associate {
            it["name"]!!.jsonPrimitive.content to Tier1Context(map(it, "apps"), map(it, "app_names"), map(it, "inputs"))
        }
    }

    @Test
    fun tier1MatchesPythonOnEveryLine() {
        val lines = Oracle.of("tier1")
        val bad = mutableListOf<String>()
        for (l in lines) {
            val text = l["text"]!!.jsonPrimitive.content
            val ctx = ctxs.getValue(l["ctx"]!!.jsonPrimitive.content)
            val exp = l["result"]
            val got = Tier1.match(text, ctx)
            val ok = if (exp == null || exp is JsonNull) got == null else {
                val e = exp.jsonObject
                got != null && got.kind == e["kind"]!!.jsonPrimitive.content &&
                    got.understood == e["understood"]!!.jsonPrimitive.content &&
                    got.earlySafe == e["early_safe"]!!.jsonPrimitive.boolean &&
                    got.calls.map { JsonObject(mapOf("name" to kotlinx.serialization.json.JsonPrimitive(it.name), "args" to it.args)) } ==
                    (e["calls"] as JsonArray).map { it.jsonObject }
            }
            if (!ok) bad.add("[${l["ctx"]!!.jsonPrimitive.content}] '$text': python=$exp kotlin=$got")
        }
        println("TIER1 PARITY: ${lines.size - bad.size}/${lines.size} lines identical")
        bad.take(30).forEach { println("  MISMATCH $it") }
        assertTrue(lines.size > 1000)
        assertEquals(0, bad.size, "Tier 1 mismatches (first: ${bad.firstOrNull()})")
    }

    @Test
    fun normalizeMatchesPython() {
        val lines = Oracle.of("normalize")
        val bad = lines.filter { Tier1.normalize(it["text"]!!.jsonPrimitive.content) != it["out"]!!.jsonPrimitive.content }
        bad.take(20).forEach { println("  NORM MISMATCH '${it["text"]}' python='${it["out"]}' kotlin='${Tier1.normalize(it["text"]!!.jsonPrimitive.content)}'") }
        println("NORMALIZE PARITY: ${lines.size - bad.size}/${lines.size}")
        assertEquals(0, bad.size)
    }

    @Test
    fun conformanceVectors() {
        val ctx = ctxs.getValue("A")
        assertEquals("set volume to 25", Tier1.normalize("Hey TV, please set the volume to twenty-five!"))
        assertEquals("again", Tier1.match("again", ctx)!!.kind)
        assertTrue(Tier1.match("volume up", ctx)!!.earlySafe)
        assertEquals(null, Tier1.match("turn on the tv and open netflix", ctx))
        assertEquals("111299001912", Tier1.resolveName("youtub", mapOf("youtube" to "111299001912")))
        assertEquals("parse alias", Tier1.parse("mute", ctx)!!.calls.single().name.let { if (it == "mute") "parse alias" else it })
    }
}
