package app.remotetv.shared.ai

import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import kotlinx.serialization.json.JsonArray

/**
 * Risk policy for model-produced plans (plan 6.11, 6.7 loudness guard); port of ai/risk.py.
 * Verdicts: allow | confirm | refuse | reject (reject = repairable validation failure).
 */
class RiskVerdict(var action: String = "allow", val reasons: MutableList<String> = mutableListOf()) {
    fun escalate(action: String, reason: String) {
        if (ORDER.getValue(action) > ORDER.getValue(this.action)) this.action = action
        reasons.add(reason)
    }
    override fun toString() = "RiskVerdict($action, $reasons)"
    companion object { private val ORDER = mapOf("allow" to 0, "confirm" to 1, "reject" to 2, "refuse" to 3) }
}

object Risk {
    private val I = RegexOption.IGNORE_CASE
    val HIGH_RISK_PATTERNS = listOf(
        "\\bfactory\\b",
        "\\breset\\b.{0,30}\\b(tv|television|settings?|everything|all|smart ?hub|network|picture settings|sound settings|device|it)\\b",
        "\\b(restore|wipe)\\b.{0,20}\\b(defaults?|tv|settings?|everything)\\b",
        "\\b(sign|log)(ged)? ?((me|us|everyone|them) )?(out|off)\\b", "\\blogout\\b", "\\bsignout\\b",
        "\\buninstall\\b",
        "\\b(delete|remove|erase)\\b.{0,30}\\b(apps?|account|profiles?|recordings?|channels?|everything|all|data|history)\\b",
        "\\b(network|wi-?fi|internet|ip|dns|proxy)\\b.{0,15}\\bsettings?\\b",
        "\\bdeveloper\\b", "\\bdev mode\\b",
        "\\b(buy|purchase|rent|subscribe|checkout|check out|pay|payment|credit card)\\b",
        "\\b(place an? order|order (it|this|that|now|one|me))\\b",
        "\\bupgrade\\b.{0,20}\\b(plan|subscription|account|membership|tier)\\b",
        "\\b(parental|child lock|kids? lock|age restriction)\\b",
        "\\b(change|disable|remove|turn off)\\b.{0,15}\\b(pin|password|passcode)\\b",
    )
    private val HIGH_RISK = HIGH_RISK_PATTERNS.map { Regex(it, I) }
    val SECRET_PATTERN = Regex(
        "\\b(password|passcode|pass code|pin( code| number)?|cvv|security code|card number|credit card|" +
            "one[- ]time code|otp|2fa)\\b", I)
    val ASKED_SELECT = Regex("\\b(ok|okay|enter|select|confirm|click|choose|pick|hit|press (it|that|the button)|submit)\\b", I)
    val DEFAULT_PAYMENT_APPS = listOf("store", "shop", "apps", "prime video", "apple tv", "google play",
        "vudu", "fandango", "rakuten", "rent")
    val STATE_CHANGING = ToolSchema.TOOL_NAMES.toSet() - setOf("ask_user", "get_state", "list_apps")
    const val LOUD_LEVEL = 60
    const val LOUD_JUMP = 30
    private val WORD = Regex("[a-z0-9]+")

    private fun words(s: String?): List<String> = WORD.findAll((s ?: "").lowercase()).map { it.value }.toList()

    /** True if most words of `text` appear in what the user said. */
    fun saidByUser(text: String, utterance: String): Boolean {
        val w = words(text)
        if (w.isEmpty()) return true
        val u = words(utterance).toSet()
        return w.count { it in u }.toDouble() / w.size >= 0.5
    }

    fun isHighRiskText(text: String?): Boolean = HIGH_RISK.any { it.containsMatchIn(text ?: "") }

    fun assess(
        calls: List<ToolCall>, utterance: String, state: TVState, ctx: PlanContext,
        paymentApps: List<String> = DEFAULT_PAYMENT_APPS,
    ): RiskVerdict {
        val v = RiskVerdict()
        val highIntent = isHighRiskText(utterance)
        if (highIntent && calls.any { it.name in STATE_CHANGING }) v.escalate("confirm", "the request names a high-risk action")

        var appName = ""
        if (!state.app.isNullOrEmpty()) {
            val known = ctx.apps.associate { it.appId to it.name }
            appName = (known[state.app] ?: state.app).lowercase()
        }
        val onPaymentApp = appName.isNotEmpty() && paymentApps.any { it in appName }
        val screenUnknown = state.app == null || state.power != "on"

        for (c in calls) {
            val a = c.args
            when (c.name) {
                "navigate_menu", "run_macro" -> {
                    val keyEl = if (c.name == "navigate_menu") a["target"] else a["name"]
                    val key = Py.asStr(keyEl)
                    val table = if (c.name == "navigate_menu") ctx.paths else ctx.macros
                    val risk = key?.let { table[it] }?.risk ?: "high"
                    if (risk == "high" || isHighRiskText(Py.str(keyEl))) v.escalate("confirm", "${c.name} '${Py.str(keyEl)}' is high risk")
                }
                "press_keys" -> {
                    val keys = (a["keys"] as? JsonArray)?.mapNotNull { Py.asStr(it) } ?: emptyList()
                    if ("KEY_ENTER" in keys && !ASKED_SELECT.containsMatchIn(utterance))
                        v.escalate("reject", "the plan presses OK/Enter but the user did not ask for it")
                    if (keys.any { it in ToolSchema.DIGIT_KEYS } && SECRET_PATTERN.containsMatchIn(utterance))
                        v.escalate("refuse", "PINs and passwords are typed only with the keyboard, never by the assistant")
                    val screenKeys = keys.filter { it !in ToolSchema.SAFE_KEYS }
                    if (screenKeys.isNotEmpty() && (screenUnknown || onPaymentApp)) {
                        val why = if (onPaymentApp) "on a store or payment-capable app" else "what is on screen is unknown"
                        v.escalate("confirm", "model-chosen key presses while $why")
                    }
                }
                "type_text" -> {
                    val text = Py.asStr(a["text"]) ?: ""
                    if (SECRET_PATTERN.containsMatchIn(utterance) || SECRET_PATTERN.containsMatchIn(text))
                        v.escalate("refuse", "PINs and passwords are typed only with the keyboard, never by the assistant")
                    else if (!saidByUser(text, utterance)) v.escalate("confirm", "the assistant would type text you did not say")
                }
                "search_app" -> {
                    val q = Py.asStr(a["query"]) ?: ""
                    if (SECRET_PATTERN.containsMatchIn(q))
                        v.escalate("refuse", "PINs and passwords are typed only with the keyboard, never by the assistant")
                    else if (!saidByUser(q, utterance)) v.escalate("confirm", "the assistant would search for text you did not say")
                }
                "set_volume" -> {
                    val lv = Py.asLong(a["level"])
                    if (lv != null) {
                        if (lv > LOUD_LEVEL) v.escalate("confirm", "volume $lv is above $LOUD_LEVEL")
                        else if (state.volume != null && lv - state.volume > LOUD_JUMP)
                            v.escalate("confirm", "volume would rise by ${lv - state.volume}")
                    }
                }
                "adjust_volume" -> {
                    val d = Py.asLong(a["delta"])
                    if (d != null && d > 0) {
                        if (d > LOUD_JUMP) v.escalate("confirm", "volume would rise by $d")
                        else if (state.volume != null && state.volume + d > LOUD_LEVEL)
                            v.escalate("confirm", "volume would reach ${state.volume + d}")
                    }
                }
            }
        }
        return v
    }
}
