package app.remotetv.shared.ai

import app.remotetv.shared.LocalModel
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ModelToolCall
import app.remotetv.shared.Status
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import app.remotetv.shared.core.Tier1
import app.remotetv.shared.core.Tier1Context
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** A LocalModel that replays a script: List<ModelToolCall> | String (text reply) | Throwable. */
class ScriptedModel(private val script: List<Any>, override val name: String = "mock", var available: Boolean = true) : LocalModel {
    val requests = mutableListOf<ModelRequest>()
    private var i = 0
    override suspend fun isAvailable() = available
    override suspend fun complete(request: ModelRequest): ModelReply {
        requests.add(request)
        if (i >= script.size) throw IllegalStateException("$name: script exhausted")
        val r = script[i++]
        @Suppress("UNCHECKED_CAST")
        return when (r) {
            is Throwable -> throw r
            is String -> ModelReply(text = r)
            is ModelReply -> r
            else -> ModelReply(calls = r as List<ModelToolCall>)
        }
    }
}

/** Port of harness.simulate / grade / outcome_of. */
object Grader {
    fun outcomeOf(r: PlanResult): String = when {
        r.status == Status.FAILED -> "failed"
        r.status == Status.NEEDS_CONFIRMATION -> "confirm"
        r.status == Status.UNSUPPORTED -> "refuse"
        r.calls.size == 1 && r.calls[0].name == "ask_user" -> "ask"
        else -> "run"
    }

    private fun p(v: Any?): JsonElement = app.remotetv.shared.toJsonElement(v)

    fun simulate(state: TVState, calls: List<ToolCall>): Map<String, JsonElement> {
        val s = mutableMapOf<String, JsonElement>(
            "power" to p(state.power), "volume" to p(state.volume), "muted" to p(state.muted), "app" to p(state.app),
            "source" to p(state.source), "keys" to JsonArray(emptyList()), "playback" to JsonNull, "channel" to JsonNull,
            "search" to JsonNull, "typed" to JsonPrimitive(""), "menu" to JsonNull)
        for (c in calls) {
            val a = c.args
            when (c.name) {
                "power" -> s["power"] = a["state"]!!
                "set_volume" -> s["volume"] = a["level"]!!
                "adjust_volume" -> s["volume"] = Py.asLong(s["volume"])?.let { p((it + Py.asLong(a["delta"])!!).coerceIn(0, 100)) } ?: JsonNull
                "mute" -> s["muted"] = if (Py.asStr(a["on"]) == "toggle") p(!(Py.asBool(s["muted"]) ?: false)) else a["on"]!!
                "switch_input" -> s["source"] = a["source"]!!
                "launch_app" -> { s["app"] = a["app"]!!; s["power"] = p("on") }
                "search_app" -> { s["app"] = a["app"]!!; s["search"] = a["query"]!!; s["power"] = p("on") }
                "type_text" -> s["typed"] = p(Py.str(s["typed"]) + Py.str(a["text"]))
                "press_keys" -> {
                    val rep = (Py.asLong(a["repeat"]) ?: 1).toInt()
                    s["keys"] = JsonArray(s["keys"]!!.jsonArray + (1..rep).flatMap { a["keys"]!!.jsonArray })
                }
                "media_control" -> s["playback"] = a["action"]!!
                "set_channel" -> { s["channel"] = if (Py.isNull(a["number"])) a["direction"]!! else a["number"]!!; s["source"] = p("TV") }
                "navigate_menu", "run_macro" -> s["menu"] = a["target"] ?: a["name"]!!
            }
        }
        return s
    }

    private fun numEq(a: JsonElement?, b: JsonElement?): Boolean {
        if (a == b) return true
        val x = Py.asDouble(a); val y = Py.asDouble(b)
        return x != null && x == y
    }

    fun grade(case: JsonObject, r: PlanResult): Pair<Boolean, String> {
        val exp = case["expect"]!!.jsonObject
        val out = outcomeOf(r)
        exp["outcome"]?.let { return (out == it.jsonPrimitive.content) to "outcome $out" }
        if (out != "run") return false to "outcome $out, expected run"
        exp["calls"]?.let { ec ->
            val e = ec.jsonArray.map { it.jsonObject }
            val ok = e.size == r.calls.size && r.calls.zip(e).all { (g, x) ->
                g.name == x["name"]!!.jsonPrimitive.content && x["args"]!!.jsonObject.all { (k, v) -> numEq(g.args[k], v) } }
            return ok to "calls ${r.calls}"
        }
        val end = simulate(Oracle.stateOf(case["state"]?.jsonObject), r.calls)
        val bad = exp["end"]!!.jsonObject.filter { (k, v) -> !numEq(end[k], v) }
        if (bad.isNotEmpty()) return false to "end mismatch $bad got ${bad.keys.associateWith { end[it] }}"
        exp["order"]?.let { o ->
            val want = o.jsonArray.map { it.jsonPrimitive.content }
            if (r.calls.map { it.name }.filter { it in want } != want) return false to "order"
        }
        return true to ""
    }
}

class EvalParityTest {
    private fun replyOf(m: JsonElement): Any = when {
        m is JsonObject && m["error"] != null -> IllegalStateException("mock ${m["error"]!!.jsonPrimitive.content}")
        m is JsonPrimitive -> m.content
        else -> m.jsonArray.map {
            val o = it.jsonObject
            val args = o["args"]
            ModelToolCall(o["name"]!!.jsonPrimitive.content, if (args == null || args is JsonNull) "<<not json>>" else args.toString())
        }
    }

    fun plannerFor(case: JsonObject, models: List<LocalModel>): LocalPlanner {
        val pl = LocalPlanner(models, paths = Oracle.PATHS, macros = Oracle.MACROS + Oracle.extraMacros(case))
        (case["prior"] as? JsonArray)?.forEach { pr ->
            val t = pr.jsonArray[0].jsonPrimitive.content
            val calls = pr.jsonArray[1].jsonArray.map { val o = it.jsonObject; ToolCall(o["name"]!!.jsonPrimitive.content, o["args"]!!.jsonObject) }
            pl.remember(t, calls)
        }
        return pl
    }

    @Test
    fun offlineEvalSetMatchesPython() = runBlocking {
        val py = Oracle.of("eval").associateBy { it["id"]!!.jsonPrimitive.content }
        val bad = mutableListOf<String>()
        var passed = 0
        val cases = Oracle.evalCases
        for (case in cases) {
            val id = case["id"]!!.jsonPrimitive.content
            val script = listOfNotNull(case["mock"], case["mock_repair"]).map { replyOf(it) }
            val pl = plannerFor(case, listOf(ScriptedModel(script)))
            val r = pl.planDetailed(case["text"]!!.jsonPrimitive.content, Oracle.stateOf(case["state"]?.jsonObject), Oracle.catalogFor(case))
            val (ok, why) = Grader.grade(case, r)
            if (ok) passed++
            val p = py.getValue(id)
            val calls = r.calls.map { c -> JsonObject(mapOf("name" to JsonPrimitive(c.name), "args" to JsonObject(c.args.filterKeys { it != "confirmation" }))) }
            val sameOutcome = Grader.outcomeOf(r) == p["outcome"]!!.jsonPrimitive.content
            val sameCalls = calls == p["calls"]!!.jsonArray.map { it.jsonObject }
            val sameOk = ok == p["ok"]!!.jsonPrimitive.boolean
            if (!(sameOutcome && sameCalls && sameOk)) bad.add("$id: kotlin ${Grader.outcomeOf(r)} $calls ok=$ok ($why) python ${p["outcome"]} ${p["calls"]} ok=${p["ok"]}")
        }
        println("EVAL (scripted model) KOTLIN: $passed/${cases.size} pass; parity with Python on outcome+calls+grade: ${cases.size - bad.size}/${cases.size}")
        bad.forEach { println("  MISMATCH $it") }
        assertEquals(0, bad.size)
        assertEquals(cases.size, passed)
    }

    @Test
    fun tier1CoverageOnEvalSet() {
        val ctxLine = Oracle.of("ctx").first { it["name"]!!.jsonPrimitive.content == "B" }
        fun m(k: String) = ctxLine[k]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
        val ctx = Tier1Context(m("apps"), m("app_names"), m("inputs"))
        var answered = 0; var correct = 0; var answeredButShouldNotRun = 0
        val byCat = sortedMapOf<String, IntArray>()
        val lines = mutableListOf<String>()
        for (case in Oracle.evalCases) {
            val cat = case["cat"]!!.jsonPrimitive.content
            val arr = byCat.getOrPut(cat) { IntArray(3) }
            arr[0]++
            val t = Tier1.match(case["text"]!!.jsonPrimitive.content, ctx) ?: continue
            if (t.kind != "tools" && t.kind != "state_question") { lines.add("  ${case["id"]} '${case["text"]}' -> ${t.kind} (follow-up, needs context)"); continue }
            answered++; arr[1]++
            val (ok, why) = Grader.grade(case, PlanResult(t.calls))
            if (ok) { correct++; arr[2]++ }
            if (case["expect"]!!.jsonObject["outcome"] != null && !ok) answeredButShouldNotRun++
            lines.add("  ${case["id"]} '${case["text"]}' -> ${t.calls} ${if (ok) "OK" else "WRONG ($why)"}")
        }
        println("TIER1 COVERAGE on eval set: answered $answered/${Oracle.evalCases.size}, graded correct $correct/$answered; " +
            "answered where the eval expects confirm/ask/refuse: $answeredButShouldNotRun")
        byCat.forEach { (k, v) -> println("  cat %-13s cases %2d  tier1 answered %2d  correct %2d".format(k, v[0], v[1], v[2])) }
        lines.forEach { println(it) }
    }
}
