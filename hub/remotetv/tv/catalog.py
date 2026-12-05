"""Candidate Samsung Tizen app ids (community lists; every id is [U] until S1 step 7).

Used to probe installed apps by REST status when the TV does not answer
`ed.installedApp.get` (newer sets). Several names have more than one candidate id.
"""
from __future__ import annotations

CATALOG: list[tuple[str, list[str], list[str]]] = [
    # (display name, candidate ids in preference order, aliases)
    ("YouTube", ["111299001912"], ["you tube"]),
    ("Netflix", ["3201907018807", "11101200001"], []),
    ("Prime Video", ["3201910019365", "org.tizen.ignition"], ["amazon", "amazon prime", "prime"]),
    ("Disney+", ["3201901017640"], ["disney plus", "disney"]),
    ("Apple TV", ["3201807016597"], ["apple tv plus", "apple"]),
    ("Spotify", ["3201606009684"], []),
    ("Hulu", ["3201601007625"], []),
    ("Plex", ["3201512006963"], []),
    ("YouTube TV", ["3201707014489"], []),
    ("Max", ["3202301029760", "3201601007230"], ["hbo", "hbo max"]),
    ("Peacock", ["3202006020991"], []),
    ("Tubi", ["3201504001965"], []),
    ("Pluto TV", ["3201808016802"], ["pluto"]),
    ("Twitch", ["3202203026841"], []),
    ("Internet", ["org.tizen.browser"], ["browser", "web browser"]),
]


def all_candidate_ids() -> list[tuple[str, str]]:
    return [(app_id, name) for name, ids, _ in CATALOG for app_id in ids]
