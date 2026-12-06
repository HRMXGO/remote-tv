package app.remotetv.shared.core

import app.remotetv.shared.ToolCall
import app.remotetv.shared.ai.Difflib
import app.remotetv.shared.jsonOf
import kotlinx.serialization.json.JsonObject

/** Tier 1 context: lowercase name/alias -> app_id; app_id -> display name; lowercase label/alias/port -> port. */
data class Tier1Context(
    val apps: Map<String, String> = emptyMap(),
    val appNames: Map<String, String> = emptyMap(),
    val inputs: Map<String, String> = emptyMap(),
)

data class Tier1Match(
    val kind: String,               // "tools" | "again" | "undo" | "state_question"
    val calls: List<ToolCall>,
    val understood: String,
    val earlySafe: Boolean = false,
    val data: JsonObject = JsonObject(emptyMap()),
)

/**
 * Tier 1 deterministic matcher (plan 6.3); exact port of hub/remotetv/core/tier1.py.
 * Never guesses: conjunctions, negations and unmatched trailing words decline (null) -> Tier 2.
 */
object Tier1 {
    private val NUM_WORDS = mapOf(
        "zero" to 0, "oh" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14,
        "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19, "twenty" to 20,
        "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
        "hundred" to 100, "a" to 1, "an" to 1, "once" to 1, "twice" to 2,
    )
    private val TENS = setOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val FILLER_PREFIX = Regex("^(?:(?:hey|ok|okay)\\s+(?:tv|remote)\\s+)?(?:please\\s+|can you\\s+|could you\\s+|would you\\s+)*")
    private val FILLER_SUFFIX = Regex("(?:\\s+please|\\s+for me|\\s+now|\\s+thanks|\\s+thank you)+$")
    private val CONJ = Regex("\\b(and|then|but|also|after|before|unless|except|while|if)\\b")
    private val NEG = Regex("\\b(not|don't|dont|never|no|stop doing|without)\\b")
    private val HYPHEN_NUM = Regex("\\b(twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)-(one|two|three|four|five|six|seven|eight|nine)\\b")
    // Python `\w` is Unicode-aware: letters, digits, underscore.
    private val NON_WORD = Regex("[^\\p{L}\\p{N}_\\s'+\\-]")
    private val WS = Regex("\\s+")
    private val THE = Regex("\\bthe\\b\\s*")
    private val DIGITS = Regex("\\d+")

    private fun wordsToNumbers(text: String): String {
        val toks = if (text.isEmpty()) emptyList() else text.split(" ").filter { it.isNotEmpty() }
        val out = mutableListOf<String>()
        var i = 0
        while (i < toks.size) {
            val t = toks[i]
            val skipArticle = t in setOf("a", "an", "oh") && (i + 1 >= toks.size || toks[i + 1] != "hundred")
            if (t in NUM_WORDS && !skipArticle) {
                var v = NUM_WORDS.getValue(t)
                var j = i + 1
                if (t in TENS && j < toks.size && toks[j] in NUM_WORDS && NUM_WORDS.getValue(toks[j]) < 10 && toks[j] !in setOf("a", "an", "oh")) {
                    v += NUM_WORDS.getValue(toks[j]); j++
                }
                if (j < toks.size && toks[j] == "hundred") {
                    v = (if (v == 0) 1 else v) * 100; j++
                }
                out.add(v.toString()); i = j
            } else {
                out.add(t); i++
            }
        }
        return out.joinToString(" ")
    }

    fun normalize(text: String): String {
        var t = text.lowercase().trim()
        t = t.replace("’", "'").replace("%", " percent")
        t = HYPHEN_NUM.replace(t) { "${it.groupValues[1]} ${it.groupValues[2]}" }
        t = NON_WORD.replace(t, " ")
        t = WS.replace(t, " ").trim()
        t = FILLER_PREFIX.replaceFirst(t, "")
        t = FILLER_SUFFIX.replace(t, "")
        t = wordsToNumbers(t)
        t = THE.replace(t, "").trim()
        t = WS.replace(t, " ")
        return t
    }

    /** Entity resolver: exact, then space-insensitive, then a strict fuzzy match. */
    fun resolveName(name: String, table: Map<String, String>, cutoff: Double = 0.82): String? {
        val n = name.trim().lowercase()
        if (n.isEmpty()) return null
        table[n]?.let { return it }
        val squash = LinkedHashMap<String, String>()
        for ((k, v) in table) squash[k.replace(" ", "").replace("+", "plus")] = v
        val ns = n.replace(" ", "").replace("+", "plus")
        squash[ns]?.let { return it }
        val m = Difflib.getCloseMatches(ns, squash.keys, 1, cutoff)
        return if (m.isNotEmpty()) squash[m[0]] else null
    }

    private fun count(s: String?, default: Int = 1): Int {
        if (s.isNullOrEmpty()) return default
        return DIGITS.find(s)?.value?.toIntOrNull() ?: default
    }

    private val DIRS = mapOf("up" to "up", "down" to "down", "left" to "left", "right" to "right")
    private val SIMPLE_KEYS = mapOf(
        "home" to "home", "go home" to "home", "home screen" to "home", "back" to "back", "go back" to "back",
        "exit" to "exit", "ok" to "ok", "okay" to "ok", "select" to "ok", "enter" to "ok", "press ok" to "ok",
        "press enter" to "ok", "menu" to "menu", "settings" to "settings", "open settings" to "settings",
        "source" to "source", "sources" to "source", "input" to "source", "info" to "info", "guide" to "guide",
        "press home" to "home", "press back" to "back",
    )
    private val MEDIA = mapOf(
        "play" to "play", "resume" to "play", "unpause" to "play", "pause" to "pause", "stop" to "stop",
        "rewind" to "rewind", "fast forward" to "fast_forward", "forward" to "fast_forward",
        "skip" to "fast_forward", "play pause" to "play_pause", "pause it" to "pause", "play it" to "play",
        "continue" to "play", "pause video" to "pause", "pause movie" to "pause", "pause show" to "pause",
    )

    private val RE_TYPE = Regex("^(?:type|write|enter text|input text)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val RE_SEARCH1 = Regex("^(?:search|find|look up)\\s+(?:on\\s+)?(.+?)\\s+for\\s+(.+)$")
    private val RE_SEARCH2 = Regex("^(?:search for|search|find|look up|look for)\\s+(.+?)\\s+(?:on|in)\\s+(.+)$")
    private val RE_ON = Regex("(?:turn|switch|power) (?:on )?(?:tv|television|it)(?: on)?|(?:tv|television) on|power on|turn on|switch on|wake (?:up )?(?:tv|television)?|wake up")
    private val RE_OFF = Regex("(?:turn|switch|power) (?:off )?(?:tv|television|it)(?: off)?|(?:tv|television) off|power off|turn off|switch off|shut (?:down|off)(?: tv| television)?|go to sleep|sleep")
    private val RE_SETVOL = Regex("(?:set )?(?:volume|vol)(?: level)?(?: to| at)? (\\d+)(?: percent)?|(?:set )?(?:volume|vol) (?:to|at) (\\d+)(?: percent)?")
    private val RE_ADJ = Regex("(?:turn (?:it |volume |sound )?(up|down)|(?:volume|vol|sound) (up|down)|(louder|quieter|softer)|turn (?:it )?(up|down) (?:volume|sound)|(?:make it )?(louder|quieter|softer))(?: (?:by )?(\\d+)(?: steps?| notches?| points?| times?| percent)?)?(?: (?:a )?(?:bit|little|little bit))?")
    private val RE_CHAN = Regex("(?:change |switch |go |turn )?(?:to )?channel (\\d+)|(?:tune to|watch) channel (\\d+)")
    private val RE_CHDIR = Regex("channel (up|down)|(next|previous) channel")
    private val RE_DIR = Regex("(?:go |move |press |scroll )?(up|down|left|right)(?: (\\d+)(?: times?)?| (\\d+) times?)?")
    private val RE_STATEQ = Regex("what(?:'s| is) (?:playing|on|on tv|on screen)|what am i watching|what(?:'s| is) (?:volume|current volume)|is (?:tv|it) on|how loud is it|status")
    private val RE_INPUT = Regex("(?:switch|change|go|turn|set)(?: back)?(?: input| source)? to (.+)|(?:input|source) (.+)|(hdmi ?\\d)")
    private val RE_INPUT_PREFIX = Regex("^(?:input|source)\\s+")
    private val RE_HDMI = Regex("hdmi ?(\\d)")
    // Closing an app: no proven close for this TV (REST DELETE, KEY_EXIT untested), so Home (as the hub).
    private val CLOSE_BARE = setOf("close", "quit", "close it", "quit it", "close this", "close app", "quit app",
        "exit app", "close the app", "quit the app", "exit the app", "close this app", "close current app",
        "close the current app")
    private val RE_CLOSE = Regex("(?:close|quit|exit|leave|get out of)(?: the)? (.+?)(?: app)?")
    private val RE_APP = Regex("(open|launch|start|run|go to|put on|watch|show me|show|play)(?: up)? (.+?)(?: app)?")

    /** The TV's own tuner (router source "TV", sent as KEY_TV). Configured input names win over these;
     *  a bare "tv" stays ambiguous (power? input?) and is left to Tier 2. */
    private val TUNER = setOf("tv", "live tv", "tv tuner", "tuner", "antenna", "regular tv", "normal tv",
        "broadcast tv", "over the air")
    private val TUNER_VERBS = setOf("open", "go to", "put on", "watch", "show me", "show")
    private fun isTuner(target: String): Boolean = target.trim().removePrefix("the ").trim() in TUNER
    private fun tuner() = tools(ToolCall("switch_input", jsonOf("source" to "TV")), "Switch to live TV")

    private fun g(m: MatchResult, i: Int): String? = m.groups[i]?.value

    private fun tools(call: ToolCall, understood: String, earlySafe: Boolean = false) =
        Tier1Match("tools", listOf(call), understood, earlySafe)

    private fun keys(k: String, n: Int) = ToolCall("press_keys", jsonOf("keys" to listOf(k), "repeat" to n, "interval_ms" to null))
    private fun launch(id: String) = ToolCall("launch_app", jsonOf("app" to id, "content" to null))

    private fun pyStrip(s: String, ch: Char): String = s.trim { it == ch }

    /** Alias of [match] (SHARED_API.md §7). */
    fun parse(raw: String, ctx: Tier1Context): Tier1Match? = match(raw, ctx)

    fun match(raw: String, ctx: Tier1Context): Tier1Match? {
        val t = normalize(raw)
        if (t.isEmpty()) return null
        if (t in setOf("again", "do that again", "repeat", "one more", "once more", "more"))
            return Tier1Match("again", emptyList(), "Repeat the last action")
        if (t in setOf("undo", "undo that", "never mind", "nevermind", "cancel that", "revert"))
            return Tier1Match("undo", emptyList(), "Undo the last action")

        RE_TYPE.find(raw.trim())?.let { m ->
            val text = pyStrip(pyStrip(m.groupValues[1].trim(), '"'), '\'')
            if (text.isNotEmpty()) return tools(ToolCall("type_text", jsonOf("text" to text, "submit" to false)), "Type \"$text\"")
        }

        RE_SEARCH1.find(t)?.let { m ->
            val appId = resolveName(m.groupValues[1], ctx.apps)
            if (appId != null) {
                val q = m.groupValues[2].trim()
                return tools(ToolCall("search_app", jsonOf("app" to appId, "query" to q)),
                    "Search ${ctx.appNames[appId] ?: m.groupValues[1]} for \"$q\"")
            }
        }
        RE_SEARCH2.find(t)?.let { m ->
            val appId = resolveName(m.groupValues[2], ctx.apps)
            if (appId != null) {
                val q = m.groupValues[1].trim()
                return tools(ToolCall("search_app", jsonOf("app" to appId, "query" to q)),
                    "Search ${ctx.appNames[appId] ?: m.groupValues[2]} for \"$q\"")
            }
        }

        if (CONJ.containsMatchIn(t)) return null
        if (NEG.containsMatchIn(t) && t !in setOf("unmute", "no sound", "mute off")) return null

        // power
        if (RE_ON.matches(t) && !t.endsWith("off")) {
            if ("off" !in t) return tools(ToolCall("power", jsonOf("state" to "on")), "Turn the TV on")
        }
        if (RE_OFF.matches(t)) {
            if ("on" !in t.split(" ")) return tools(ToolCall("power", jsonOf("state" to "off")), "Turn the TV off")
        }

        // mute
        if (t in setOf("mute", "mute tv", "mute it", "mute sound", "mute audio", "silence", "quiet", "no sound", "sound off", "mute on"))
            return tools(ToolCall("mute", jsonOf("on" to true)), "Mute", earlySafe = true)
        if (t in setOf("unmute", "unmute tv", "unmute it", "sound on", "mute off", "turn sound on", "turn sound back on"))
            return tools(ToolCall("mute", jsonOf("on" to false)), "Unmute", earlySafe = true)
        if (t == "toggle mute") return tools(ToolCall("mute", jsonOf("on" to "toggle")), "Toggle mute")

        // volume
        RE_SETVOL.matchEntire(t)?.let { m ->
            val lvl = (g(m, 1) ?: g(m, 2))!!.toBigIntegerOrNullSafe()
            if (lvl != null && lvl in 0L..100L) return tools(ToolCall("set_volume", jsonOf("level" to lvl)), "Set volume to $lvl")
            return null
        }
        RE_ADJ.matchEntire(t)?.let { m ->
            val word = (1..5).firstNotNullOf { g(m, it) }
            val up = word == "up" || word == "louder"
            val n = count(g(m, 6), 1)
            if (n < 1 || n > 50) return null
            val delta = if (up) n else -n
            return tools(ToolCall("adjust_volume", jsonOf("delta" to delta)),
                "Volume ${if (up) "up" else "down"}${if (n == 1) "" else " by $n"}", earlySafe = n == 1)
        }

        // channel
        RE_CHAN.matchEntire(t)?.let { m ->
            val num = g(m, 1) ?: g(m, 2)!!
            val v = num.toBigIntegerOrNullSafe() ?: return null
            return tools(ToolCall("set_channel", jsonOf("number" to v, "direction" to null)), "Channel ${num}")
        }
        RE_CHDIR.matchEntire(t)?.let { m ->
            val d = if (g(m, 1) == "up" || g(m, 2) == "next") "up" else "down"
            return tools(ToolCall("set_channel", jsonOf("number" to null, "direction" to d)), "Channel $d")
        }

        // simple keys and directions
        SIMPLE_KEYS[t]?.let { k -> return tools(keys(k, 1), "Press $k") }
        RE_DIR.matchEntire(t)?.let { m ->
            val n = count(g(m, 2) ?: g(m, 3), 1)
            if (n in 1..20) {
                val k = DIRS.getValue(m.groupValues[1])
                return tools(keys(k, n), "${k.replaceFirstChar { it.uppercase() }}${if (n == 1) "" else " ×$n"}")
            }
        }

        // media
        MEDIA[t]?.let { a ->
            return tools(ToolCall("media_control", jsonOf("action" to a)),
                a.replace("_", " ").replaceFirstChar { it.uppercase() }, earlySafe = a == "play" || a == "pause")
        }

        // state questions
        if (RE_STATEQ.matches(t))
            return Tier1Match("state_question", listOf(ToolCall("get_state", JsonObject(emptyMap()))), "Report what the hub knows")

        // inputs
        RE_INPUT.matchEntire(t)?.let { m ->
            var target = (g(m, 1) ?: g(m, 2) ?: g(m, 3))!!.trim()
            target = RE_INPUT_PREFIX.replace(target, "")
            val port = resolveName(target, ctx.inputs)
            if (port != null) return tools(ToolCall("switch_input", jsonOf("source" to port)), "Switch to $target")
            if (isTuner(target)) return tuner()
            RE_HDMI.matchEntire(target)?.let { hm ->
                val p = "HDMI${hm.groupValues[1]}"
                return tools(ToolCall("switch_input", jsonOf("source" to p)), "Switch to $p")
            }
            val appId = resolveName(target, ctx.apps)
            if (appId != null) return tools(launch(appId), "Open ${ctx.appNames[appId] ?: target}")
            return null
        }

        // apps
        if (t in CLOSE_BARE) return tools(keys("home", 1), "Close the app (back to Home)")
        RE_CLOSE.matchEntire(t)?.let { m ->
            val closeId = resolveName(m.groupValues[1], ctx.apps) ?: return null
            return tools(keys("home", 1), "Close ${ctx.appNames[closeId] ?: m.groupValues[1]} (back to Home)")
        }
        RE_APP.matchEntire(t)?.let { m ->
            val appId = resolveName(m.groupValues[2], ctx.apps)
            if (appId != null) return tools(launch(appId), "Open ${ctx.appNames[appId] ?: m.groupValues[2]}")
            // "start/run/play the tv" could mean power: only these verbs mean the tuner
            if (m.groupValues[1] in TUNER_VERBS && isTuner(m.groupValues[2])) return tuner()
            return null
        }
        val appId = ctx.apps[t] ?: ctx.apps[t.removeSuffix(" app")]
        if (appId != null) return tools(launch(appId), "Open ${ctx.appNames[appId] ?: t}")
        if (t != "tv" && t != "the tv" && isTuner(t)) return tuner()     // "live tv", "antenna"
        return null
    }

    /** Python int() of an ASCII digit string. */
    private fun String.toBigIntegerOrNullSafe(): Long? = toLongOrNull()
}
