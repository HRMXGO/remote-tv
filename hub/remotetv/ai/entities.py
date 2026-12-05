"""Entity resolver: fuzzy matching of app and input names (plan 6.1)."""
from __future__ import annotations

import difflib
import re
import unicodedata

from remotetv.interfaces import AppInfo

DEFAULT_INPUTS = ("TV", "HDMI1", "HDMI2", "HDMI3", "HDMI4")

# Common spoken / misheard variants. Keys are normalized.
APP_ALIASES = {
    "you tube": "youtube", "u tube": "youtube", "yt": "youtube",
    "net flicks": "netflix", "netflicks": "netflix", "net flix": "netflix",
    "prime": "prime video", "amazon": "prime video", "amazon prime": "prime video",
    "amazon prime video": "prime video",
    "disney": "disney+", "disney plus": "disney+", "disneyplus": "disney+",
    "hulu": "hulu", "who lou": "hulu",
    "apple tv plus": "apple tv", "apple tv+": "apple tv",
    "max": "max", "hbo": "max", "hbo max": "max",
    "spotify": "spotify", "spot a fly": "spotify",
    "plex": "plex", "plecks": "plex",
    "paramount plus": "paramount+", "paramount": "paramount+",
    "peacock": "peacock",
}

INPUT_WORDS = {
    "one": "1", "two": "2", "three": "3", "four": "4",
    "to": "2", "too": "2", "for": "4", "won": "1",
}


def norm(s: str) -> str:
    s = unicodedata.normalize("NFKC", s).casefold()
    s = re.sub(r"[^\w+ ]+", " ", s)
    return re.sub(r"\s+", " ", s).strip()


def resolve_app(name: str, apps: list[AppInfo], aliases: dict[str, str] | None = None) -> AppInfo | None:
    """Return the catalog app for `name` (id, name, alias or close match), else None."""
    if not name or not apps:
        return None
    n = norm(name)
    by_id = {a.app_id: a for a in apps}
    if name in by_id:
        return by_id[name]
    by_name = {norm(a.name): a for a in apps}
    if n in by_name:
        return by_name[n]
    merged = dict(APP_ALIASES)
    if aliases:
        merged.update({norm(k): norm(v) for k, v in aliases.items()})
    target = merged.get(n)
    if target and target in by_name:
        return by_name[target]
    # "the youtube app" -> strip filler words
    stripped = norm(re.sub(r"\b(the|app|application|channel)\b", " ", n))
    if stripped in by_name:
        return by_name[stripped]
    if merged.get(stripped) in by_name:
        return by_name[merged[stripped]]
    # Spaceless compare: "you tube" == "youtube"
    squashed = {k.replace(" ", ""): v for k, v in by_name.items()}
    if stripped.replace(" ", "") in squashed:
        return squashed[stripped.replace(" ", "")]
    close = difflib.get_close_matches(stripped, list(by_name.keys()), n=2, cutoff=0.8)
    if len(close) == 1:
        return by_name[close[0]]
    return None


def resolve_input(source: str, inputs: tuple[str, ...] | list[str] = DEFAULT_INPUTS) -> str | None:
    n = norm(source)
    n = re.sub(r"\b(input|port|source)\b", " ", n).strip()
    for w, d in INPUT_WORDS.items():
        n = re.sub(rf"\b{w}\b", d, n)
    squashed = n.replace(" ", "")
    for inp in inputs:
        if squashed == norm(inp).replace(" ", ""):
            return inp
    if squashed in ("tv", "antenna", "livetv", "cable", "broadcast", "aerial"):
        return "TV" if "TV" in inputs else None
    return None


def rank_apps(apps: list[AppInfo], utterance: str, limit: int = 40) -> list[AppInfo]:
    """Cap and rank injected catalog: apps mentioned in the utterance first, then catalog order."""
    u = norm(utterance)

    def score(a: AppInfo) -> float:
        nm = norm(a.name)
        if nm and nm in u:
            return 2.0
        return max((difflib.SequenceMatcher(None, nm, w).ratio() for w in u.split()), default=0.0)

    ranked = sorted(enumerate(apps), key=lambda ia: (-round(score(ia[1]), 1), ia[0]))
    return [a for _, a in ranked[:limit]]
