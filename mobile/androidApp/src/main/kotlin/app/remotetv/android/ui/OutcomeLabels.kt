package app.remotetv.android.ui

import app.remotetv.shared.Outcome
import app.remotetv.shared.Status

/** How an outcome is stated in the feed (v4 3.4: "Done" only when a signal confirmed it). */
object OutcomeLabels {
    fun label(o: Outcome): String = when (o.status) {
        Status.VERIFIED -> "Done"
        Status.SENT_UNVERIFIED -> if (isToggle(o)) "Toggled" else "Sent"
        Status.FAILED -> "Failed"
        Status.UNSUPPORTED -> "Can't do that"
        Status.NEEDS_CONFIRMATION -> "Needs your OK"
        Status.CANCELLED -> "Cancelled"
    }

    /** "Didn't work?" is offered on unconfirmed results. */
    fun offerDidntWork(o: Outcome): Boolean = o.status == Status.SENT_UNVERIFIED

    fun isToggle(o: Outcome): Boolean {
        if (o.source == "key" && (o.input == "mute" || o.input == "power" || o.input == "play_pause")) return true
        val toolArgsToggle = { name: String, args: String -> name == "mute" && args.contains("toggle") }
        if (o.source == "tool" && toolArgsToggle(o.input, o.data.toString())) return true
        return o.steps.isNotEmpty() && o.steps.all { toolArgsToggle(it.tool, it.args.toString()) }
    }

    /** Whether the outcome belongs in the feed. Plain button presses that worked are not shown. */
    fun showInFeed(o: Outcome): Boolean = when (o.source) {
        "key" -> o.status == Status.FAILED || o.status == Status.UNSUPPORTED
        "text" -> o.status != Status.VERIFIED && o.status != Status.SENT_UNVERIFIED
        else -> true
    }

    fun title(o: Outcome): String = when (o.source) {
        "nl" -> "“${o.input}”"
        "key" -> o.input.replace('_', ' ')
        "tool" -> o.input.replace('_', ' ')
        else -> o.input
    }

    fun tierLabel(o: Outcome): String? = when (o.tier) {
        null -> null
        "tier1" -> "fast path"
        else -> o.tier
    }
}
