"""Tier 1 conformance vectors (plan 4.9, 6.3): text in -> exact tool call or decline."""
from __future__ import annotations

import pytest

import _brain_util  # noqa: F401  (sys.path)
from remotetv.core.tier1 import Tier1Context, match, normalize

CTX = Tier1Context(
    apps={"netflix": "3201907018807", "youtube": "111299001912", "prime video": "3201910019365",
          "disney+": "3201901017640", "you tube": "111299001912", "amazon": "3201910019365"},
    app_names={"3201907018807": "Netflix", "111299001912": "YouTube", "3201910019365": "Prime Video",
               "3201901017640": "Disney+"},
    inputs={"hdmi1": "HDMI1", "playstation": "HDMI1", "ps5": "HDMI1", "xbox": "HDMI2"},
)

VECTORS = [
    ("volume 20", ("set_volume", {"level": 20})),
    ("Set the volume to twenty five", ("set_volume", {"level": 25})),
    ("volume up", ("adjust_volume", {"delta": 1})),
    ("turn it up by 5", ("adjust_volume", {"delta": 5})),
    ("volume down three", ("adjust_volume", {"delta": -3})),
    ("louder", ("adjust_volume", {"delta": 1})),
    ("quieter please", ("adjust_volume", {"delta": -1})),
    ("mute", ("mute", {"on": True})),
    ("unmute", ("mute", {"on": False})),
    ("Turn on the TV", ("power", {"state": "on"})),
    ("turn the tv off", ("power", {"state": "off"})),
    ("power off", ("power", {"state": "off"})),
    ("Open Netflix", ("launch_app", {"app": "3201907018807", "content": None})),
    ("launch you tube", ("launch_app", {"app": "111299001912", "content": None})),
    ("netflix", ("launch_app", {"app": "3201907018807", "content": None})),
    ("put on amazon", ("launch_app", {"app": "3201910019365", "content": None})),
    ("switch to the PlayStation", ("switch_input", {"source": "HDMI1"})),
    ("hdmi 2", ("switch_input", {"source": "HDMI2"})),
    ("go to netflix", ("launch_app", {"app": "3201907018807", "content": None})),
    ("search YouTube for lo-fi beats", ("search_app", {"app": "111299001912", "query": "lo-fi beats"})),
    ("search for cats on youtube", ("search_app", {"app": "111299001912", "query": "cats"})),
    ("go home", ("press_keys", {"keys": ["home"], "repeat": 1, "interval_ms": None})),
    ("back", ("press_keys", {"keys": ["back"], "repeat": 1, "interval_ms": None})),
    ("down 3", ("press_keys", {"keys": ["down"], "repeat": 3, "interval_ms": None})),
    ("go left two times", ("press_keys", {"keys": ["left"], "repeat": 2, "interval_ms": None})),
    ("ok", ("press_keys", {"keys": ["ok"], "repeat": 1, "interval_ms": None})),
    ("pause", ("media_control", {"action": "pause"})),
    ("resume", ("media_control", {"action": "play"})),
    ("fast forward", ("media_control", {"action": "fast_forward"})),
    ("channel 7", ("set_channel", {"number": 7, "direction": None})),
    ("channel up", ("set_channel", {"number": None, "direction": "up"})),
    ("type hello world", ("type_text", {"text": "hello world", "submit": False})),
    ("what's playing", ("get_state", {})),
    ("switch to tv", ("switch_input", {"source": "TV"})),
    ("go back to live TV", ("switch_input", {"source": "TV"})),
    ("switch to antenna", ("switch_input", {"source": "TV"})),
    ("watch tv", ("switch_input", {"source": "TV"})),
    ("put on the antenna", ("switch_input", {"source": "TV"})),
    ("live tv", ("switch_input", {"source": "TV"})),
    ("go back to netflix", ("launch_app", {"app": "3201907018807", "content": None})),
    # close <app>: Home (no proven app close on this TV); bare "exit" stays the Exit key
    ("close netflix", ("press_keys", {"keys": ["home"], "repeat": 1, "interval_ms": None})),
    ("please quit youtube", ("press_keys", {"keys": ["home"], "repeat": 1, "interval_ms": None})),
    ("exit the netflix app", ("press_keys", {"keys": ["home"], "repeat": 1, "interval_ms": None})),
    ("get out of netflix", ("press_keys", {"keys": ["home"], "repeat": 1, "interval_ms": None})),
    ("close the app", ("press_keys", {"keys": ["home"], "repeat": 1, "interval_ms": None})),
    ("exit", ("press_keys", {"keys": ["exit"], "repeat": 1, "interval_ms": None})),
]

DECLINE = [
    "turn on the tv and open netflix",      # conjunction
    "don't mute",                           # negation
    "open some app I like",                 # unknown entity
    "volume 150",                           # out of range
    "make the picture brighter",            # not a Tier 1 intent
    "switch to the cable thing",            # unknown input
    "mute the tv then pause",
    "turn on game mode",
    "tv",                                   # bare: power or input? left to Tier 2
    "start the tv",                         # could mean power on
    "close the door",                       # close: not an app
    "close netflix and open youtube",       # conjunction
]


@pytest.mark.parametrize("text,expected", VECTORS)
def test_vectors(text, expected):
    m = match(text, CTX)
    assert m is not None and m.kind in ("tools", "state_question"), text
    assert len(m.calls) == 1
    assert (m.calls[0].name, m.calls[0].args) == expected


@pytest.mark.parametrize("text", DECLINE)
def test_declines(text):
    assert match(text, CTX) is None


def test_followups_and_early_safe():
    assert match("again", CTX).kind == "again"
    assert match("undo that", CTX).kind == "undo"
    assert match("volume up", CTX).early_safe
    assert not match("volume up 5", CTX).early_safe
    assert not match("volume 20", CTX).early_safe
    assert match("mute", CTX).early_safe


def test_normalize():
    assert normalize("Hey TV, please set the volume to twenty-five!") == "set volume to 25"
