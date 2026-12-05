package app.remotetv.android.ui

import app.remotetv.shared.LinkState
import app.remotetv.shared.TvSnapshot
import kotlinx.serialization.json.JsonPrimitive

/** Button decisions that depend on the TV state. Pure, so they are unit-tested. */
object ButtonLogic {
    /**
     * Power, like the web remote: on -> turn off, standby/off -> turn on, unknown -> ask (null).
     * The smart "power" key only turns the TV off with strong evidence, which a 2020 TU7000 never
     * gives, so on that set the first press used to answer "TV is already on".
     */
    fun powerTarget(power: String?): Boolean? = when (power) {
        "on", "art" -> false
        "standby", "off" -> true
        else -> null
    }

    /** Mute: explicit on/off when the state is known (confirmed over UPnP), else the toggle. */
    fun muteArg(muted: Boolean?): JsonPrimitive = if (muted == null) JsonPrimitive("toggle") else JsonPrimitive(!muted)

    /**
     * The volume the slider shows. A state poll can miss the volume once (the TV is slow to answer)
     * while the TV link is up; keep the last value then, so the slider doesn't swap with − / + under
     * the owner's finger. Without a TV link there is no volume.
     */
    /** Send each edit as it is typed? Only with the gadget's USB keyboard (see RemoteViewModel.keyboardChanged). */
    fun typesLive(textMethods: List<String>): Boolean = "hid_typing" in textMethods

    fun shownVolume(last: Int?, s: TvSnapshot): Int? = when {
        s.tv != LinkState.CONNECTED -> null
        s.volume != null -> s.volume
        else -> last
    }
}
