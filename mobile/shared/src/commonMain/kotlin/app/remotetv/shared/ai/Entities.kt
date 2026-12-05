package app.remotetv.shared.ai

import app.remotetv.shared.AppInfo

/** NFKC normalization (Python `unicodedata.normalize("NFKC", s)`). */
expect fun nfkc(s: String): String

/** Entity resolver: fuzzy matching of app and input names (plan 6.1); port of ai/entities.py. */
object Entities {
    val DEFAULT_INPUTS = listOf("TV", "HDMI1", "HDMI2", "HDMI3", "HDMI4")

    val APP_ALIASES = mapOf(
        "you tube" to "youtube", "u tube" to "youtube", "yt" to "youtube",
        "net flicks" to "netflix", "netflicks" to "netflix", "net flix" to "netflix",
        "prime" to "prime video", "amazon" to "prime video", "amazon prime" to "prime video",
        "amazon prime video" to "prime video",
        "disney" to "disney+", "disney plus" to "disney+", "disneyplus" to "disney+",
        "hulu" to "hulu", "who lou" to "hulu",
        "apple tv plus" to "apple tv", "apple tv+" to "apple tv",
        "max" to "max", "hbo" to "max", "hbo max" to "max",
        "spotify" to "spotify", "spot a fly" to "spotify",
        "plex" to "plex", "plecks" to "plex",
        "paramount plus" to "paramount+", "paramount" to "paramount+",
        "peacock" to "peacock",
    )

    private val INPUT_WORDS = listOf(
        "one" to "1", "two" to "2", "three" to "3", "four" to "4",
        "to" to "2", "too" to "2", "for" to "4", "won" to "1",
    )
    private val INPUT_WORD_RES = INPUT_WORDS.map { (w, d) -> Regex("\\b$w\\b") to d }

    private val NORM_STRIP = Regex("[^\\p{L}\\p{N}_+ ]+")
    private val WS = Regex("\\s+")
    private val FILLER = Regex("\\b(the|app|application|channel)\\b")
    private val INPUT_FILLER = Regex("\\b(input|port|source)\\b")

    fun norm(s: String): String {
        var t = nfkc(s).lowercase()
        t = NORM_STRIP.replace(t, " ")
        return WS.replace(t, " ").trim()
    }

    /** Return the catalog app for `name` (id, name, alias or close match), else null. */
    fun resolveApp(name: String, apps: List<AppInfo>, aliases: Map<String, String>? = null): AppInfo? {
        if (name.isEmpty() || apps.isEmpty()) return null
        val n = norm(name)
        val byId = apps.associateBy { it.appId }
        byId[name]?.let { return it }
        val byName = LinkedHashMap<String, AppInfo>()
        for (a in apps) byName[norm(a.name)] = a
        byName[n]?.let { return it }
        val merged = HashMap(APP_ALIASES)
        aliases?.forEach { (k, v) -> merged[norm(k)] = norm(v) }
        merged[n]?.let { tgt -> byName[tgt]?.let { return it } }
        val stripped = norm(FILLER.replace(n, " "))
        byName[stripped]?.let { return it }
        merged[stripped]?.let { tgt -> byName[tgt]?.let { return it } }
        val squashed = LinkedHashMap<String, AppInfo>()
        for ((k, v) in byName) squashed[k.replace(" ", "")] = v
        squashed[stripped.replace(" ", "")]?.let { return it }
        val close = Difflib.getCloseMatches(stripped, byName.keys, 2, 0.8)
        return if (close.size == 1) byName[close[0]] else null
    }

    fun resolveInput(source: String, inputs: List<String> = DEFAULT_INPUTS): String? {
        var n = norm(source)
        n = INPUT_FILLER.replace(n, " ").trim()
        for ((re, d) in INPUT_WORD_RES) n = re.replace(n, d)
        val squashed = n.replace(" ", "")
        for (inp in inputs) if (squashed == norm(inp).replace(" ", "")) return inp
        if (squashed in setOf("tv", "antenna", "livetv", "cable", "broadcast", "aerial")) return if ("TV" in inputs) "TV" else null
        return null
    }

    /** Apps mentioned in the utterance first (score rounded to 0.1), then catalog order; capped. */
    fun rankApps(apps: List<AppInfo>, utterance: String, limit: Int = 40): List<AppInfo> {
        val u = norm(utterance)
        val words = u.split(" ").filter { it.isNotEmpty() }
        fun score(a: AppInfo): Double {
            val nm = norm(a.name)
            if (nm.isNotEmpty() && nm in u) return 2.0
            return words.maxOfOrNull { Difflib.ratio(nm, it) } ?: 0.0
        }
        return apps.withIndex()
            .sortedWith(compareBy<IndexedValue<AppInfo>> { -pyRound1(score(it.value)) }.thenBy { it.index })
            .take(limit).map { it.value }
    }

    /** Python round(x, 1) (banker's rounding on the decimal repr, close enough for ratios). */
    internal fun pyRound1(x: Double): Double {
        val scaled = x * 10
        val fl = kotlin.math.floor(scaled)
        val diff = scaled - fl
        val r = when {
            diff > 0.5 -> fl + 1
            diff < 0.5 -> fl
            else -> if (fl % 2.0 == 0.0) fl else fl + 1
        }
        return r / 10
    }
}
