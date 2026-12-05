package app.remotetv.shared.ai

import app.remotetv.shared.ModelRequest
import app.remotetv.shared.ModelUnavailable
import app.remotetv.shared.Status
import app.remotetv.shared.TVState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Power mode: Inkling-2-Mini on a home GPU machine through its OpenAI-compatible server. */
class PowerModelTest {
    private val system = Prompt.SYSTEM_PROMPT + "\n" + ToolSchema.jsonOutputInstructions()   // as LocalPlanner sends it
    private fun req(user: String = "volume 20", repair: String? = null, timeoutMs: Long = 5000) =
        ModelRequest(system, user, ToolSchema.toolSpecs(), ToolSchema.toolsJson(), repair, timeoutMs)

    /** Same request body as the hub's provider with the hub's dgx-spark config. */
    @Test fun requestBodyMatchesTheHub() {
        val user = "<tv_data>{\"power\":\"on\"}</tv_data>\n<request>turn it up a bit</request>"
        val kt = OpenAiCompatModel("http://spark.test:8000/v1").buildBody(req(user))
        val out = python("""
import json, sys
sys.path.insert(0, '.')
from remotetv.ai import prompt
from remotetv.ai.providers.openai_compat import OpenAICompatProvider
user = sys.stdin.read()
p = OpenAICompatProvider(base_url='http://spark.test:8000/v1', model='inkling-2-mini', tool_choice='auto',
                         extra_body={'chat_template_kwargs': {'reasoning_effort': 'none'}})
print(json.dumps(p.build_body(prompt.SYSTEM_PROMPT, [{'role': 'user', 'text': user}])))
""".trimIndent(), stdin = user)
        val py = Json.parseToJsonElement(out).jsonObject
        assertEquals(py.keys, kt.keys)
        for (k in py.keys) assertEquals(py[k], kt[k], "body field $k differs from the hub")
    }

    @Test fun repairTurnAndExtraBody() {
        val m = OpenAiCompatModel("http://spark.test:8000/v1/", model = "m", extraBody = buildJsonObject { put("top_k", 1) })
        val body = m.buildBody(req(repair = "Plan rejected"))
        val msgs = body["messages"]!!.jsonArray
        assertEquals(listOf("system", "user", "user"), msgs.map { it.jsonObject["role"]!!.jsonPrimitive.content })
        assertEquals("Plan rejected", msgs[2].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(1, body["top_k"]!!.jsonPrimitive.int)
        assertEquals("http://spark.test:8000/v1", m.baseUrl)
    }

    @Test fun parsesToolCallsTextAndErrors() {
        val m = OpenAiCompatModel("http://x/v1")
        val r = m.parseReply("""{"choices":[{"message":{"content":"","tool_calls":[
            {"id":"a","type":"function","function":{"name":"set_volume","arguments":"{\"level\":20}"}},
            {"id":"b","type":"function","function":{"name":"mute","arguments":{"state":true}}},
            {"id":"c","type":"function","function":{"name":"get_state"}}]}}]}""")
        assertEquals(listOf("set_volume", "mute", "get_state"), r.calls.map { it.name })
        assertEquals(listOf("""{"level":20}""", """{"state":true}""", "{}"), r.calls.map { it.argsJson })
        assertEquals("", r.text)
        assertEquals("""{"calls":[]}""", m.parseReply("""{"choices":[{"message":{"content":"{\"calls\":[]}"}}]}""").text)
        assertFailsWith<ModelUnavailable> { m.parseReply("<html>bad gateway</html>") }
        assertFailsWith<ModelUnavailable> { m.parseReply("""{"error":{"message":"model not loaded"}}""") }
    }

    @Test fun plansThroughARealServer() = runBlocking<Unit> {
        FakeAiServer().use { srv ->
            val m = OpenAiCompatModel(srv.url + "/v1")
            val r = LocalPlanner(listOf(m)).planDetailed("volume 20", TVState(power = "on", volume = 5), emptyList())
            assertEquals(null, r.status, r.message)
            assertEquals("set_volume", r.calls.single().name)
            assertEquals("power", r.provider)
            val sent = Json.parseToJsonElement(srv.chatBodies.single()).jsonObject
            assertEquals("inkling-2-mini", sent["model"]!!.jsonPrimitive.content)
            assertTrue(sent["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content == Prompt.SYSTEM_PROMPT)
            m.close()
        }
    }

    @Test fun serverErrorsAndTimeoutsAreNoReplyCases() = runBlocking<Unit> {
        FakeAiServer().use { srv ->
            srv.chatStatus = 503; srv.chatReply = """{"error":"loading"}"""
            val r = LocalPlanner(listOf(OpenAiCompatModel(srv.url + "/v1"))).planDetailed("dim it", TVState(power = "on"), emptyList())
            assertEquals(Status.FAILED, r.status)
            assertEquals(UNREACHABLE_MESSAGE, r.message)
            assertEquals("error", r.attempts.single()["kind"])

            srv.chatStatus = 200; srv.chatDelayMs = 2000
            val slow = OpenAiCompatModel(srv.url + "/v1", timeoutMs = 300)
            val t = LocalPlanner(listOf(slow), deadlineMs = 5000).planDetailed("dim it", TVState(power = "on"), emptyList())
            assertEquals("timeout", t.attempts.single()["kind"])
            assertTrue(t.elapsedMs < 1500, "the power model's own timeout applies: ${t.elapsedMs} ms")
        }
        // nothing listening at all
        val refused = LocalPlanner(listOf(OpenAiCompatModel("http://127.0.0.1:9/v1"))).planDetailed("dim it", TVState(), emptyList())
        assertEquals(UNREACHABLE_MESSAGE, refused.message)
    }

    @Test fun toolsAreTheSharedSchemaAsOpenAiFunctions() {
        val tools = OpenAiCompatModel.TOOLS
        assertEquals(ToolSchema.toolSpecs().map { it.name }, tools.map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content })
        assertTrue(tools.all { it.jsonObject["type"]!!.jsonPrimitive.content == "function" })
        assertTrue(tools.all { (it.jsonObject["function"]!!.jsonObject["parameters"] as? JsonObject) != null })
    }
}
