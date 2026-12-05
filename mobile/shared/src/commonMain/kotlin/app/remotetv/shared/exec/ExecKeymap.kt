package app.remotetv.shared.exec

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Brain-side knowledge the executor lacks (plan 4.2); port of hub/remotetv/execclient/keymap.py:
 * logical key -> HID usage (Samsung keyboard map, 5.6), US layout for hid_typing (6.9),
 * Samsung32 IR codes (5.7), CEC opcodes (5.4, 6.6). [U] values are unverified on the owner's TV.
 */
object ExecKeymap {
    const val SHIFT = 0x02
    const val GUI = 0x08

    data class HidKey(val iface: String, val usage: Int, val mods: Int)

    val HID_KEYS: Map<String, HidKey> = mapOf(
        "up" to HidKey("kbd", 0x52, 0), "down" to HidKey("kbd", 0x51, 0),
        "left" to HidKey("kbd", 0x50, 0), "right" to HidKey("kbd", 0x4F, 0),
        "ok" to HidKey("kbd", 0x28, 0), "enter" to HidKey("kbd", 0x28, 0),
        "back" to HidKey("kbd", 0x29, 0), "esc" to HidKey("kbd", 0x29, 0),
        "backspace" to HidKey("kbd", 0x2A, 0), "delete" to HidKey("kbd", 0x2A, 0),
        "tab" to HidKey("kbd", 0x2B, 0), "space" to HidKey("kbd", 0x2C, 0),
        "settings" to HidKey("kbd", 0xE3, 0),
        "red" to HidKey("kbd", 0x3A, 0), "green" to HidKey("kbd", 0x3B, 0),
        "yellow" to HidKey("kbd", 0x3C, 0), "blue" to HidKey("kbd", 0x3D, 0),
        "home" to HidKey("kbd", 0x3E, 0),
        "source" to HidKey("kbd", 0x3F, 0),
        "channel_list" to HidKey("kbd", 0x40, 0),
        "mute" to HidKey("kbd", 0x41, 0),
        "volume_down" to HidKey("kbd", 0x42, 0),
        "volume_up" to HidKey("kbd", 0x43, 0),
        "channel_down" to HidKey("kbd", 0x44, 0),
        "channel_up" to HidKey("kbd", 0x45, 0),
        "play_pause" to HidKey("consumer", 0xCD, 0), "play" to HidKey("consumer", 0xB0, 0),
        "pause" to HidKey("consumer", 0xB1, 0), "stop" to HidKey("consumer", 0xB7, 0),
        "next" to HidKey("consumer", 0xB5, 0), "previous" to HidKey("consumer", 0xB6, 0),
        "fast_forward" to HidKey("consumer", 0xB3, 0), "rewind" to HidKey("consumer", 0xB4, 0),
    )

    val SAMSUNG_TO_LOGICAL: Map<String, String> = mapOf(
        "KEY_UP" to "up", "KEY_DOWN" to "down", "KEY_LEFT" to "left", "KEY_RIGHT" to "right",
        "KEY_ENTER" to "ok", "KEY_RETURN" to "back", "KEY_HOME" to "home", "KEY_SOURCE" to "source",
        "KEY_MUTE" to "mute", "KEY_VOLUP" to "volume_up", "KEY_VOLDOWN" to "volume_down",
        "KEY_CHUP" to "channel_up", "KEY_CHDOWN" to "channel_down", "KEY_CH_LIST" to "channel_list",
        "KEY_MENU" to "settings", "KEY_RED" to "red", "KEY_GREEN" to "green", "KEY_YELLOW" to "yellow",
        "KEY_CYAN" to "blue", "KEY_PLAY" to "play", "KEY_PAUSE" to "pause", "KEY_STOP" to "stop",
        "KEY_FF" to "fast_forward", "KEY_REWIND" to "rewind", "KEY_PLAY_BACK" to "play_pause",
    )

    val IR_CODES: Map<String, String> = mapOf(
        "power_on" to "0xE0E09966", "power_off" to "0xE0E019E6", "power" to "0xE0E040BF",
        "source" to "0xE0E0807F",
        "volume_up" to "0xE0E0E01F", "volume_down" to "0xE0E0D02F", "mute" to "0xE0E0F00F",
        "up" to "0xE0E006F9", "down" to "0xE0E08679", "left" to "0xE0E0A659", "right" to "0xE0E046B9",
        "ok" to "0xE0E016E9", "back" to "0xE0E01AE5", "home" to "0xE0E09E61",
        "channel_up" to "0xE0E048B7", "channel_down" to "0xE0E008F7",
        "play" to "0xE0E0E21D", "pause" to "0xE0E052AD", "stop" to "0xE0E0629D",
        "fast_forward" to "0xE0E012ED", "rewind" to "0xE0E0A25D",
    )

    const val CEC_TV = 0
    const val CEC_BROADCAST = 15
    const val CEC_IMAGE_VIEW_ON = 0x04
    const val CEC_STANDBY = 0x36
    const val CEC_USER_CONTROL_PRESSED = 0x44
    const val CEC_USER_CONTROL_RELEASED = 0x45
    const val CEC_GIVE_POWER_STATUS = 0x8F
    const val CEC_REPORT_POWER_STATUS = 0x90
    const val CEC_GIVE_AUDIO_STATUS = 0x71
    const val CEC_REPORT_AUDIO_STATUS = 0x7A
    const val CEC_SET_STREAM_PATH = 0x86
    val CEC_POWER_STATUS = mapOf(0x00 to "on", 0x01 to "standby", 0x02 to "on", 0x03 to "standby")

    /** US layout: char -> (mods, usage). Anything absent is rejected before sending (6.9). */
    val US_LAYOUT: Map<Char, Pair<Int, Int>> = buildMap {
        "abcdefghijklmnopqrstuvwxyz".forEachIndexed { i, c ->
            put(c, 0 to 0x04 + i); put(c.uppercaseChar(), SHIFT to 0x04 + i)
        }
        "1234567890".forEachIndexed { i, c -> put(c, 0 to 0x1E + i) }
        "!@#$%^&*()".forEachIndexed { i, c -> put(c, SHIFT to 0x1E + i) }
        listOf(
            Triple(' ', 0x2C, null), Triple('-', 0x2D, '_'), Triple('=', 0x2E, '+'), Triple('[', 0x2F, '{'),
            Triple(']', 0x30, '}'), Triple('\\', 0x31, '|'), Triple(';', 0x33, ':'), Triple('\'', 0x34, '"'),
            Triple('`', 0x35, '~'), Triple(',', 0x36, '<'), Triple('.', 0x37, '>'), Triple('/', 0x38, '?'),
            Triple('\n', 0x28, null),
        ).forEach { (c, u, s) -> put(c, 0 to u); if (s != null) put(s, SHIFT to u) }
    }
    val BACKSPACE = 0 to 0x2A

    fun logical(name: String): String = SAMSUNG_TO_LOGICAL[name] ?: name

    /** Args for a `hid.key` tap for a logical or Samsung key name, or null if unmapped. */
    fun hidKey(name: String): JsonObject? {
        val m = HID_KEYS[logical(name)] ?: return null
        return buildJsonObject { put("iface", m.iface); put("usage", m.usage); put("mods", m.mods); put("action", "tap") }
    }

    fun irCode(name: String): String? = IR_CODES[logical(name)]

    fun unsupportedChars(text: String): Set<Char> = text.filter { it !in US_LAYOUT }.toSet()

    /** [(mods, usage)] for `hid.seq`. Throws IllegalArgumentException on unsupported characters. */
    fun textKeys(text: String): List<Pair<Int, Int>> {
        val bad = unsupportedChars(text)
        require(bad.isEmpty()) { "characters not on the TV keyboard layout: '${bad.sorted().joinToString("")}'" }
        return text.map { US_LAYOUT.getValue(it) }
    }

    /** Plan 6.9: keep the longest common prefix, Backspace the rest, type the remainder. */
    fun typingEdit(typed: String, new: String): Pair<Int, String> {
        var p = 0
        while (p < typed.length && p < new.length && typed[p] == new[p]) p++
        return (typed.length - p) to new.substring(p)
    }

    /** `hid.seq` batches (at most [batch] keys each) that turn [typed] into [new]. */
    fun typingBatches(typed: String, new: String, batch: Int = 64): List<List<Pair<Int, Int>>> {
        val (back, rest) = typingEdit(typed, new)
        val keys = List(back) { BACKSPACE } + textKeys(rest)
        return keys.chunked(batch)
    }
}
