"""Risk policy for model-produced plans (plan 6.11, 6.7 loudness guard).

The gate works on intent: it cannot see what a key press will confirm on screen.
Verdicts:
  allow   - run the plan
  confirm - the user must confirm on the phone first (status needs_confirmation)
  refuse  - never run (e.g. the model typing a PIN or password; rule 4)
  reject  - the plan breaks a hard rule (OK/Enter not asked for); treated like a
            validation failure so the planner can repair it once
Tier 0 buttons and Tier 1 never pass through here.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field

from remotetv.interfaces import ToolCall, TVState

from . import schema
from .validate import PlanContext

HIGH_RISK_PATTERNS = [
    r"\bfactory\b",
    r"\breset\b.{0,30}\b(tv|television|settings?|everything|all|smart ?hub|network|picture settings|sound settings|device|it)\b",
    r"\b(restore|wipe)\b.{0,20}\b(defaults?|tv|settings?|everything)\b",
    r"\b(sign|log)(ged)? ?((me|us|everyone|them) )?(out|off)\b", r"\blogout\b", r"\bsignout\b",
    r"\buninstall\b",
    r"\b(delete|remove|erase)\b.{0,30}\b(apps?|account|profiles?|recordings?|channels?|everything|all|data|history)\b",
    r"\b(network|wi-?fi|internet|ip|dns|proxy)\b.{0,15}\bsettings?\b",
    r"\bdeveloper\b", r"\bdev mode\b",
    r"\b(buy|purchase|rent|subscribe|checkout|check out|pay|payment|credit card)\b",
    r"\b(place an? order|order (it|this|that|now|one|me))\b",
    r"\bupgrade\b.{0,20}\b(plan|subscription|account|membership|tier)\b",
    r"\b(parental|child lock|kids? lock|age restriction)\b",
    r"\b(change|disable|remove|turn off)\b.{0,15}\b(pin|password|passcode)\b",
]
_HIGH_RISK = [re.compile(p, re.I) for p in HIGH_RISK_PATTERNS]

SECRET_PATTERN = re.compile(
    r"\b(password|passcode|pass code|pin( code| number)?|cvv|security code|card number|credit card|"
    r"one[- ]time code|otp|2fa)\b", re.I)

ASKED_SELECT = re.compile(
    r"\b(ok|okay|enter|select|confirm|click|choose|pick|hit|press (it|that|the button)|submit)\b", re.I)

DEFAULT_PAYMENT_APPS = ("store", "shop", "apps", "prime video", "apple tv", "google play",
                        "vudu", "fandango", "rakuten", "rent")

STATE_CHANGING = set(schema.TOOL_NAMES) - {"ask_user", "get_state", "list_apps"}
LOUD_LEVEL = 60
LOUD_JUMP = 30


def _words(s: str) -> list[str]:
    return re.findall(r"[a-z0-9]+", (s or "").casefold())


def said_by_user(text: str, utterance: str) -> bool:
    """True if most words of `text` appear in what the user said (model may not invent text to type)."""
    w = _words(text)
    if not w:
        return True
    u = set(_words(utterance))
    return sum(1 for x in w if x in u) / len(w) >= 0.5


def is_high_risk_text(text: str) -> bool:
    return any(p.search(text or "") for p in _HIGH_RISK)


@dataclass
class RiskVerdict:
    action: str = "allow"                     # allow | confirm | refuse | reject
    reasons: list[str] = field(default_factory=list)

    def escalate(self, action: str, reason: str) -> None:
        order = {"allow": 0, "confirm": 1, "reject": 2, "refuse": 3}
        if order[action] > order[self.action]:
            self.action = action
        self.reasons.append(reason)


def assess(calls: list[ToolCall], utterance: str, state: TVState, ctx: PlanContext,
           payment_apps: tuple[str, ...] = DEFAULT_PAYMENT_APPS) -> RiskVerdict:
    v = RiskVerdict()
    high_intent = is_high_risk_text(utterance)
    changes_state = any(c.name in STATE_CHANGING for c in calls)
    if high_intent and changes_state:
        v.escalate("confirm", "the request names a high-risk action")

    app_name = ""
    if state.app:
        known = {a.app_id: a.name for a in ctx.apps}
        app_name = (known.get(state.app) or state.app).casefold()
    on_payment_app = bool(app_name) and any(p in app_name for p in payment_apps)
    screen_unknown = state.app is None or state.power not in ("on",)

    for c in calls:
        if c.name in ("navigate_menu", "run_macro"):
            key = c.args.get("target") if c.name == "navigate_menu" else c.args.get("name")
            table = ctx.paths if c.name == "navigate_menu" else ctx.macros
            info = table.get(key)
            risk = info.risk if info else "high"
            if risk == "high" or is_high_risk_text(str(key)):
                v.escalate("confirm", f"{c.name} '{key}' is high risk")
        elif c.name == "press_keys":
            keys = c.args.get("keys") or []
            if "KEY_ENTER" in keys and not ASKED_SELECT.search(utterance or ""):
                v.escalate("reject", "the plan presses OK/Enter but the user did not ask for it")
            if any(k in schema.DIGIT_KEYS for k in keys) and SECRET_PATTERN.search(utterance or ""):
                v.escalate("refuse", "PINs and passwords are typed only with the keyboard, never by the assistant")
            screen_keys = [k for k in keys if k not in schema.SAFE_KEYS]
            if screen_keys and (screen_unknown or on_payment_app):
                why = "on a store or payment-capable app" if on_payment_app else "what is on screen is unknown"
                v.escalate("confirm", f"model-chosen key presses while {why}")
        elif c.name == "type_text":
            if SECRET_PATTERN.search(utterance or "") or SECRET_PATTERN.search(c.args.get("text") or ""):
                v.escalate("refuse", "PINs and passwords are typed only with the keyboard, never by the assistant")
            elif not said_by_user(c.args.get("text") or "", utterance):
                v.escalate("confirm", "the assistant would type text you did not say")
        elif c.name == "search_app":
            if SECRET_PATTERN.search(c.args.get("query") or ""):
                v.escalate("refuse", "PINs and passwords are typed only with the keyboard, never by the assistant")
            elif not said_by_user(c.args.get("query") or "", utterance):
                v.escalate("confirm", "the assistant would search for text you did not say")
        elif c.name == "set_volume":
            lv = c.args.get("level")
            if isinstance(lv, int):
                if lv > LOUD_LEVEL:
                    v.escalate("confirm", f"volume {lv} is above {LOUD_LEVEL}")
                elif state.volume is not None and lv - state.volume > LOUD_JUMP:
                    v.escalate("confirm", f"volume would rise by {lv - state.volume}")
        elif c.name == "adjust_volume":
            d = c.args.get("delta")
            if isinstance(d, int) and d > 0:
                if d > LOUD_JUMP:
                    v.escalate("confirm", f"volume would rise by {d}")
                elif state.volume is not None and state.volume + d > LOUD_LEVEL:
                    v.escalate("confirm", f"volume would reach {state.volume + d}")
    return v
