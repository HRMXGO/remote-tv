package app.remotetv.android.ui

import app.remotetv.shared.LinkState
import app.remotetv.shared.TvSnapshot
import kotlinx.serialization.json.JsonPrimitive

/** High-level rendering surface for the Android remote screen. */
enum class RemoteSurface {
    /** No TV host configured yet (first-time setup). */
    SETUP,
    /** Saved TV is connecting or offline/dropped: show lightweight Turn on TV + Pairing/Settings. */
    POWER_READY,
    /** Genuine pairing or refusal error requiring user action, with Pairing/Settings and Turn on TV. */
    NEEDS_ACTION,
    /** Active authenticated WebSocket session: show full remote controls. */
    FULL_REMOTE,
}

/** Button decisions that depend on the TV state. Pure, so they are unit-tested. */
object ButtonLogic {
    /** Gate full remote rendering strictly on an active authenticated connection for a saved host. */
    fun remoteSurface(tvHost: String?, link: LinkState): RemoteSurface = when {
        tvHost.isNullOrBlank() || link == LinkState.ABSENT -> RemoteSurface.SETUP
        link == LinkState.CONNECTED -> RemoteSurface.FULL_REMOTE
        link == LinkState.NEEDS_PAIRING || link == LinkState.DENIED -> RemoteSurface.NEEDS_ACTION
        else -> RemoteSurface.POWER_READY
    }

    /**
     * Power button target for the remote UI:
     * - Disconnected or unknown power -> always explicit ON (true), never a dialog or stale OFF.
     * - Connected and on/art -> explicit OFF (false).
     * - Connected and standby/off -> explicit ON (true).
     */
    fun powerAction(link: LinkState, power: String?): Boolean =
        !(link == LinkState.CONNECTED && (power == "on" || power == "art"))

    /** Gate remote control dispatch (keys, volume, apps, inputs, keyboard, NL) on authenticated link. */
    fun canDispatchRemoteCommand(link: LinkState): Boolean = link == LinkState.CONNECTED

    /** Avoid stale Quick Settings tile clicks when offline or after the configured TV host changed. */
    fun canDispatchTileClick(link: LinkState, observedHost: String?, currentHost: String?): Boolean {
        if (link != LinkState.CONNECTED) return false
        val cur = currentHost?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val obs = observedHost?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return obs.equals(cur, ignoreCase = true)
    }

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

    /** Send each edit as it is typed? Only when the keyboard session uses the gadget's USB keyboard
     *  (see RemoteViewModel.keyboardChanged); unknown means not yet: wait for Submit. */
    fun typesLive(method: String?): Boolean = method == "hid_typing"

    /** Characters the keyboard can't take ("any" = everything), so the sheet can say which. */
    fun untypable(text: String, charset: String): String =
        if (charset == "any") "" else text.filter { it !in charset }.toSet().joinToString("")

    /**
     * The volume the slider shows. A state poll can miss the volume once (the TV is slow to answer)
     * while the TV link is up; keep the last value then, so the slider doesn't swap with − / + under
     * the owner's finger. Without a TV link there is no volume.
     */
    fun shownVolume(last: Int?, s: TvSnapshot): Int? = when {
        s.tv != LinkState.CONNECTED -> null
        s.volume != null -> s.volume
        else -> last
    }
}
