package app.remotetv.shared.ai

import app.remotetv.shared.AppInfo
import app.remotetv.shared.TVState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files

/** Runs the Python oracle (hub/remotetv) once per test JVM and caches its JSON lines. */
object Oracle {
    val repo: File by lazy {
        val p = System.getProperty("remotetv.repo") ?: error("system property remotetv.repo not set")
        File(p)
    }
    val hub: File get() = File(repo, "hub")

    val lines: List<JsonObject> by lazy {
        val script = Files.createTempFile("ai_parity_oracle", ".py").toFile()
        script.writeText(Oracle::class.java.getResource("/ai_parity_oracle.py")!!.readText())
        val py = File(hub, ".venv/bin/python").takeIf { it.exists() }?.path ?: "python3"
        val proc = ProcessBuilder(py, script.path).directory(hub).redirectErrorStream(false).start()
        val out = proc.inputStream.bufferedReader().readText()
        val err = proc.errorStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "oracle failed: $err" }
        out.lines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
    }

    fun of(type: String) = lines.filter { it["type"]!!.jsonPrimitive.content == type }

    val evalCases: List<JsonObject> by lazy {
        File(hub, "remotetv/ai/evals/general.jsonl").readLines().filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it).jsonObject }
    }

    // harness.py constants
    val CATALOG = listOf(
        AppInfo("3201907018807", "Netflix"), AppInfo("111299001912", "YouTube"),
        AppInfo("3201910019365", "Prime Video"), AppInfo("3201901017640", "Disney+"),
        AppInfo("3201601007625", "Hulu"), AppInfo("3201606009684", "Spotify"),
        AppInfo("3201807016597", "Apple TV"), AppInfo("3202301029760", "Max"),
        AppInfo("3201512006963", "Plex"), AppInfo("3201710015037", "Samsung TV Plus"),
        AppInfo("3201710014981", "Paramount+"),
    )
    val PATHS = listOf(
        PathInfo("Picture mode", "medium", "set"), PathInfo("Game mode", "medium", "toggle"),
        PathInfo("Factory reset", "high", "open"), PathInfo("Sign out of Samsung account", "high", "open"),
    )
    val MACROS = listOf(PathInfo("Movie night", "low", "macro"))
    val DEFAULT_STATE = mapOf("power" to "on", "volume" to 20, "muted" to false, "app" to null, "source" to null)

    fun catalogFor(case: JsonObject): List<AppInfo> = CATALOG + ((case["extra_apps"] as? JsonArray) ?: JsonArray(emptyList()))
        .map { val o = it.jsonObject; AppInfo(o["id"]!!.jsonPrimitive.content, o["name"]!!.jsonPrimitive.content) }

    fun extraMacros(case: JsonObject): List<PathInfo> = ((case["extra_macros"] as? JsonArray) ?: JsonArray(emptyList())).map {
        val o = it.jsonObject
        PathInfo(o["name"]!!.jsonPrimitive.content, o["risk"]?.jsonPrimitive?.content ?: "medium", o["kind"]?.jsonPrimitive?.content ?: "open")
    }

    /** Merged state dict (DEFAULT_STATE + case.state) as TVState. */
    fun stateOf(stateObj: JsonObject?): TVState {
        fun g(k: String): JsonElement? = stateObj?.get(k) ?: DEFAULT_STATE[k]?.let { app.remotetv.shared.toJsonElement(it) } ?: JsonNull
        fun s(k: String) = (g(k) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
        return TVState(power = s("power"), volume = s("volume")?.toInt(), muted = s("muted")?.toBooleanStrict(),
            app = s("app"), source = s("source"))
    }
}
