package app.remotetv.shared.tv

/** Candidate Samsung Tizen app ids (hub/remotetv/tv/catalog.py). Every id is unverified [U]. */
object TvCatalog {
    data class Entry(val name: String, val ids: List<String>, val aliases: List<String>)

    val CATALOG: List<Entry> = listOf(
        Entry("YouTube", listOf("111299001912"), listOf("you tube")),
        Entry("Netflix", listOf("3201907018807", "11101200001"), emptyList()),
        Entry("Prime Video", listOf("3201910019365", "org.tizen.ignition"), listOf("amazon", "amazon prime", "prime")),
        Entry("Disney+", listOf("3201901017640"), listOf("disney plus", "disney")),
        Entry("Apple TV", listOf("3201807016597"), listOf("apple tv plus", "apple")),
        Entry("Spotify", listOf("3201606009684"), emptyList()),
        Entry("Hulu", listOf("3201601007625"), emptyList()),
        Entry("Plex", listOf("3201512006963"), emptyList()),
        Entry("YouTube TV", listOf("3201707014489"), emptyList()),
        Entry("Max", listOf("3202301029760", "3201601007230"), listOf("hbo", "hbo max")),
        Entry("Peacock", listOf("3202006020991"), emptyList()),
        Entry("Tubi", listOf("3201504001965"), emptyList()),
        Entry("Pluto TV", listOf("3201808016802"), listOf("pluto")),
        Entry("Twitch", listOf("3202203026841"), emptyList()),
        Entry("Internet", listOf("org.tizen.browser"), listOf("browser", "web browser")),
    )

    /** (app id, display name) for every candidate id, in preference order. */
    fun allCandidateIds(): List<Pair<String, String>> = CATALOG.flatMap { e -> e.ids.map { it to e.name } }
}
