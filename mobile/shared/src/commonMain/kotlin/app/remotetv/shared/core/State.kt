package app.remotetv.shared.core

import app.remotetv.shared.TVState
import app.remotetv.shared.monoMs

/** State model (plan 4.4); port of hub/remotetv/core/state.py. */
data class Field(var value: Any? = null, var source: String? = null, var evidence: String? = null, var ts: Long? = null) {
    fun ageMs(now: Long): Long? = ts?.let { now - it }
}

class ChannelHealth {
    val ok = mutableMapOf<String, Int>()
    val fail = mutableMapOf<String, Int>()
    val lastError = mutableMapOf<String, String>()
    private val downUntil = mutableMapOf<String, Long>()
    val unreliableVerifiers = mutableSetOf<String>()

    fun record(channel: String, delivered: Boolean, error: String = "") {
        if (delivered) {
            ok[channel] = (ok[channel] ?: 0) + 1
            downUntil.remove(channel)
        } else {
            fail[channel] = (fail[channel] ?: 0) + 1
            lastError[channel] = error
            downUntil[channel] = monoMs() + DEMOTE_MS
        }
    }

    fun isDown(channel: String): Boolean = downUntil[channel]?.let { monoMs() < it } ?: false
    fun status(channel: String): String = if (isDown(channel)) "down" else if (channel in ok) "ok" else "unknown"
    fun clear(channel: String) {
        ok.remove(channel); fail.remove(channel); lastError.remove(channel); downUntil.remove(channel)
    }

    companion object { const val DEMOTE_MS = 10_000L }
}

class StateStore(val tvId: String, audioOutput: String) {
    val f: Map<String, Field> = FIELDS.associateWith { Field() }
    private val listeners = mutableListOf<() -> Unit>()
    val health = ChannelHealth()
    val channels = mutableMapOf<String, String>()
    var running: String? = null
    var volumeMode: String = if (audioOutput == "tv_speakers") "absolute" else "relative"

    init { set("audio_output", audioOutput, "config") }

    fun onChange(fn: () -> Unit) { listeners += fn }
    fun changed() { for (fn in listeners.toList()) runCatching { fn() } }

    fun set(name: String, value: Any?, source: String?, evidence: String? = null, notify: Boolean = true) {
        val fld = f.getValue(name)
        val changed = fld.value != value
        fld.value = value; fld.source = source; fld.evidence = evidence; fld.ts = monoMs()
        if (changed && notify) changed()
    }

    fun get(name: String): Any? = f.getValue(name).value

    fun powerStrongOn(): Boolean = f.getValue("power").let { it.value == "on" && it.evidence == "strong" }

    fun clearTvState() {
        val before = snapshotValues()
        for (k in listOf("power", "app", "input", "volume", "mute")) {
            val fld = f.getValue(k)
            fld.value = null; fld.source = null; fld.evidence = null; fld.ts = null
        }
        channels.remove("samsung_ws")
        health.clear("samsung_ws")
        health.clear("upnp")
        if (snapshotValues() != before) changed()
    }

    fun applyTvState(st: TVState, source: String = "tv") {
        val before = snapshotValues()
        val ev = st.evidence
        set("power", st.power, if (st.power != null) source else null, ev["power"], notify = false)
        if (st.volume != null || st.power != "on") set("volume", st.volume, if (st.volume != null) "upnp" else null, notify = false)
        if (st.muted != null || st.power != "on") set("mute", st.muted, if (st.muted != null) "upnp" else null, notify = false)
        if (st.app != null) set("app", st.app, source, notify = false)
        else if (st.power != "on") set("app", null, null, notify = false)
        if (st.source != null) set("input", st.source, source, notify = false)
        if (snapshotValues() != before) changed()
    }

    fun snapshotValues(): Map<String, Any?> = f.mapValues { it.value.value }

    fun toTvState(): TVState = TVState(
        power = get("power") as String?, volume = get("volume") as Int?, muted = get("mute") as Boolean?,
        app = get("app") as String?, source = get("input") as String?,
        evidence = f.filterValues { it.evidence != null }.mapValues { it.value.evidence!! },
    )

    companion object { val FIELDS = listOf("power", "app", "input", "audio_output", "volume", "mute") }
}
