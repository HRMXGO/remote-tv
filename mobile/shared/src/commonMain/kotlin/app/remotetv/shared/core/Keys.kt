package app.remotetv.shared.core

/** Logical key table (plan 8.5 profile `keys`); port of hub/remotetv/core/keys.py. */
data class KeyDef(
    val samsung: String?,
    val hid: Pair<String, Int>? = null,   // (iface "kbd" | "consumer", usage)
    val ir: String? = null,               // samsung32 code
)

object Keys {
    val KEYS: Map<String, KeyDef> = buildMap {
        put("power", KeyDef("KEY_POWER", null, "0xE0E040BF"))
        put("volume_up", KeyDef("KEY_VOLUP", "kbd" to 67, "0xE0E0E01F"))
        put("volume_down", KeyDef("KEY_VOLDOWN", "kbd" to 66, "0xE0E0D02F"))
        put("mute", KeyDef("KEY_MUTE", "consumer" to 0xE2, "0xE0E0F00F"))
        put("home", KeyDef("KEY_HOME", null, "0xE0E09E61"))
        put("back", KeyDef("KEY_RETURN", "kbd" to 41, "0xE0E01AE5"))
        put("exit", KeyDef("KEY_EXIT", null, "0xE0E0B44B"))
        put("ok", KeyDef("KEY_ENTER", "kbd" to 40, "0xE0E016E9"))
        put("up", KeyDef("KEY_UP", "kbd" to 82, "0xE0E006F9"))
        put("down", KeyDef("KEY_DOWN", "kbd" to 81, "0xE0E08679"))
        put("left", KeyDef("KEY_LEFT", "kbd" to 80, "0xE0E0A659"))
        put("right", KeyDef("KEY_RIGHT", "kbd" to 79, "0xE0E046B9"))
        put("menu", KeyDef("KEY_MENU", null, "0xE0E058A7"))
        put("settings", KeyDef("KEY_MENU", null, "0xE0E058A7"))
        put("tools", KeyDef("KEY_TOOLS", null, "0xE0E0D22D"))
        put("source", KeyDef("KEY_SOURCE", "kbd" to 63, "0xE0E0807F"))
        put("info", KeyDef("KEY_INFO", null, "0xE0E0F807"))
        put("guide", KeyDef("KEY_GUIDE", null, "0xE0E0F20D"))
        put("play", KeyDef("KEY_PLAY", "consumer" to 0xB0, "0xE0E0E21D"))
        put("pause", KeyDef("KEY_PAUSE", "consumer" to 0xB1, "0xE0E052AD"))
        put("play_pause", KeyDef(null, "consumer" to 0xCD, null))
        put("stop", KeyDef("KEY_STOP", "consumer" to 0xB7, "0xE0E0629D"))
        put("rewind", KeyDef("KEY_REWIND", "consumer" to 0xB4, "0xE0E0A25D"))
        put("fast_forward", KeyDef("KEY_FF", "consumer" to 0xB3, "0xE0E012ED"))
        put("channel_up", KeyDef("KEY_CHUP", null, "0xE0E048B7"))
        put("channel_down", KeyDef("KEY_CHDOWN", null, "0xE0E008F7"))
        put("hdmi", KeyDef("KEY_HDMI"))
        put("hdmi1", KeyDef("KEY_HDMI1"))
        put("hdmi2", KeyDef("KEY_HDMI2"))
        put("hdmi3", KeyDef("KEY_HDMI3"))
        put("hdmi4", KeyDef("KEY_HDMI4"))
        put("backspace", KeyDef(null, "kbd" to 42, null))
        put("tv", KeyDef("KEY_TV"))
        val digitIr = listOf("0xE0E08877", "0xE0E020DF", "0xE0E0A05F", "0xE0E0609F", "0xE0E010EF",
            "0xE0E0906F", "0xE0E050AF", "0xE0E030CF", "0xE0E0B04F", "0xE0E0708F")
        for (d in 0..9) put("$d", KeyDef("KEY_$d", "kbd" to (if (d == 0) 39 else 30 + d - 1), digitIr[d]))
    }

    /** Keys that change what the TV UI shows (risk rule 6.11.2). */
    val CONFIRM_KEYS = setOf("ok")
    val OPPOSITE = mapOf("up" to "down", "down" to "up", "left" to "right", "right" to "left",
        "volume_up" to "volume_down", "volume_down" to "volume_up")

    val ALIASES = mapOf(
        "enter" to "ok", "select" to "ok", "return" to "back", "vol_up" to "volume_up", "vol_down" to "volume_down",
        "volumeup" to "volume_up", "volumedown" to "volume_down", "ff" to "fast_forward", "chup" to "channel_up",
        "chdown" to "channel_down", "playpause" to "play_pause",
    )

    /** Accept logical names, aliases or raw Samsung KEY_* names. */
    fun normalize(name: String?): String? {
        if (name == null) return null
        var k = name.trim().lowercase().replace("-", "_").replace(" ", "_")
        k = ALIASES[k] ?: k
        if (k in KEYS) return k
        if (name.uppercase().startsWith("KEY_")) {
            val up = name.uppercase()
            for ((logical, d) in KEYS) if (d.samsung == up) return logical
        }
        return null
    }
}
