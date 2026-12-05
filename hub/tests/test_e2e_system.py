"""End to end: real processes (simulator + mock executor + hub) driven over the real hub API.

A phone pairs over HTTPS, opens the WSS session and uses every feature; each assertion checks
the Samsung simulator's own state or event log, i.e. that the effect reached the "TV".
Tier 2 goes to a fake OpenAI-compatible LLM server (no cloud). Runs twice: with the mock
executor (Pi full hub: CEC / USB keyboard reach the simulator through the bridge) and without
(Mac + TV over Wi-Fi only, the morning's first test).
"""
from __future__ import annotations

import asyncio

import pytest

from _e2e_stack import HubWS, pair, running_stack

pytestmark = pytest.mark.asyncio

YT = "111299001912"
NFLX = "3201907018807"


def keys_since(log: list[dict], seq: int, channel: str | None = None) -> list[str]:
    return [e["key"] for e in log if e["kind"] == "key" and e["seq"] > seq and not e.get("ignored")
            and (channel is None or e["channel"] == channel)]


def last_seq(log: list[dict]) -> int:
    return log[-1]["seq"] if log else 0


@pytest.mark.parametrize("with_executor", [False, True], ids=["wifi-only", "with-executor"])
async def test_full_system(with_executor: bool):
    async with running_stack(with_executor=with_executor) as st:
        # ---- the hub says which real components it loaded
        hub_out = st.log_text("hub")
        assert "TV driver : REAL  SamsungTVDriver" in hub_out, hub_out
        assert "AI planner: REAL  LLMPlanner" in hub_out and "fake-llm(OpenAICompatProvider" in hub_out
        assert ("Executor  : REAL  SocketExecutorClient" in hub_out) == with_executor, hub_out

        # ---- pairing over the real API: bad code refused, good code once, then single-use
        async with st.http.get(st.hub_url + "/v1/health") as r:
            health = await r.json()
            assert r.status == 200 and health["pairing_open"] is True and health["cert_sha256"]
        status, _ = await pair(st, code="AAAA-AAAA")
        assert status == 401
        status, creds = await pair(st, code=st.pairing["code"])
        assert status == 200 and creds["role"] == "owner" and creds["full_credential"], creds
        status, _ = await pair(st, secret=st.pairing["secret"])
        assert status == 401, "pairing window must be single-use"
        auth = {"Authorization": f"Bearer {creds['full_credential']}"}

        async with HubWS(st, creds["full_credential"]) as ph:
            caps = ph.welcome["caps"]
            assert caps["tier2"] is True
            assert caps["volume_mode"] == "absolute"
            assert {"port": "HDMI2", "label": "Xbox"} in caps["inputs"]
            assert caps["components"]["tv"] == "remotetv.tv.make_driver"
            assert ("hid_typing" in caps["text_methods"]) == with_executor

            # ---- D-pad keys reach the TV in order, over the Samsung remote socket
            seq = last_seq(await st.sim_log())
            for k in ("up", "down", "left", "right", "ok", "back", "home"):
                r = await ph.key(k)
                assert r["status"] == "sent_unverified" and r["channel"] == "samsung_ws", r
            await asyncio.sleep(0.2)
            assert keys_since(await st.sim_log(), seq) == ["KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT",
                                                           "KEY_ENTER", "KEY_RETURN", "KEY_HOME"]

            # ---- volume: absolute (UPnP, verified by readback), relative, and a key
            r = await ph.tool("set_volume", level=20)
            assert r["status"] == "verified" and (await st.sim_state())["volume"] == 20, r
            r = await ph.tool("adjust_volume", delta=3)
            assert r["status"] in ("verified", "sent_unverified"), r
            await st.wait_sim(lambda s: s["volume"] == 23)
            await ph.key("volume_down")
            await st.wait_sim(lambda s: s["volume"] == 22)

            # ---- mute: absolute setter, then the toggle key
            r = await ph.tool("mute", on=True)
            assert r["status"] == "verified" and (await st.sim_state())["muted"] is True, r
            r = await ph.tool("mute", on=False)
            assert r["status"] == "verified" and (await st.sim_state())["muted"] is False, r
            await ph.key("mute")
            await st.wait_sim(lambda s: s["muted"] is True)
            await ph.tool("mute", on=False)

            # ---- inputs
            r = await ph.tool("switch_input", source="HDMI2")
            assert r["status"] == "sent_unverified", r
            await st.wait_sim(lambda s: s["source"] == "HDMI2")

            # ---- apps: list, launch (verified by the TV's app status)
            r = await ph.tool("list_apps")
            names = {a["name"] for a in r["data"]["apps"]}
            assert {"YouTube", "Netflix", "Prime Video"} <= names, names
            r = await ph.tool("launch_app", app="YouTube")
            assert r["status"] == "verified", r
            assert (await st.sim_state())["foreground"] == YT

            # ---- text entry: the TV's keyboard is open; type, revise, submit
            await st.sim_post("/_sim/ime", {"open": True})
            kb = (await ph.request("kbd.open", {}))[-1]["body"]
            assert kb["open"] is True
            assert kb["method"] == ("hid_typing" if with_executor else "network_text"), kb
            r = await ph.result("cmd.text", {"kbd_session": kb["kbd_session"], "rev": 1, "text": "star"})
            assert r["status"] in ("sent_unverified", "verified"), r
            r = await ph.result("cmd.text", {"kbd_session": kb["kbd_session"], "rev": 2, "text": "star wars",
                                             "submit": True})
            assert r["status"] in ("sent_unverified", "verified"), r
            s = await st.wait_sim(lambda s: s["submitted"] == ["star wars"])
            assert s["ime_open"] is False
            if with_executor:     # the characters really came over the USB keyboard
                assert any(e["channel"] == "usb" and e["kind"] == "char" and e["accepted"]
                           for e in await st.sim_log())
            await ph.request("kbd.close", {})

            # ---- natural language, Tier 1 (no model)
            n_llm = len(st.llm.requests)
            frames = await ph.say("volume 15", "u1")
            route = next(f["body"] for f in frames if f["t"] == "nl.route")
            res = frames[-1]["body"]
            assert route["tier"] == 1 and res["status"] == "verified", frames
            assert (await st.sim_state())["volume"] == 15
            frames = await ph.say("open netflix", "u2")
            assert frames[-1]["body"]["status"] == "verified", frames
            assert (await st.sim_state())["foreground"] == NFLX
            frames = await ph.say("undo", "u3")     # undo applies to the last undoable turn (volume)
            assert frames[-1]["t"] == "nl.result", frames
            assert len(st.llm.requests) == n_llm, "Tier 1 must not call the model"

            # ---- natural language, Tier 2 through the (fake) OpenAI-compatible LLM
            await ph.key("home")
            await st.wait_sim(lambda s: s["foreground"] is None)
            st.llm.rules.append(("prime", [("launch_app", {"app": "Prime Video", "content": None}),
                                           ("set_volume", {"level": 25})]))
            frames = await ph.say("I feel like watching something on prime, and make the sound 25", "u4")
            route = next(f["body"] for f in frames if f["t"] == "nl.route")
            res = frames[-1]["body"]
            assert route["tier"] == 2, frames
            assert res["status"] in ("verified", "sent_unverified"), frames
            assert len(st.llm.requests) == n_llm + 1
            req = st.llm.requests[-1]
            assert req["model"] == "fake-model" and any(t["function"]["name"] == "launch_app" for t in req["tools"])
            s = await st.wait_sim(lambda s: s["foreground"] == "3201910019365" and s["volume"] == 25)
            # a model answer that is not a tool call fails closed, changing nothing
            frames = await ph.say("tell me a joke about the weather", "u5")
            assert frames[-1]["t"] == "nl.result" and frames[-1]["body"]["status"] == "failed", frames
            assert (await st.sim_state())["volume"] == 25

            # ---- one-shot HTTPS (Shortcuts / widgets)
            async with st.http.get(st.hub_url + "/v1/state", headers=auth) as r:
                body = await r.json()
                assert r.status == 200 and body["volume"]["value"] == 25, body
            async with st.http.post(st.hub_url + "/v1/command", headers=auth,
                                    json={"id": "01E2E0000000000000000000A1", "kind": "text", "text": "mute"}) as r:
                body = await r.json()
                assert r.status == 200 and body["status"] == "verified", body
            assert (await st.sim_state())["muted"] is True
            async with st.http.get(st.hub_url + "/v1/apps", headers=auth) as r:
                assert r.status == 200 and len((await r.json())["apps"]) >= 5

            # ---- power off, then on (WoL; plus CEC through the executor when present)
            r = await ph.tool("power", state="off")
            assert r["status"] in ("verified", "sent_unverified"), r
            assert r["channel"] == ("cec" if with_executor else "samsung_ws"), r
            await st.wait_sim(lambda s: s["power"] == "standby")
            r = await ph.tool("power", state="on")
            assert r["status"] == "verified", r
            s = await st.wait_sim(lambda s: s["power"] == "on")
            log = await st.sim_log()
            assert any(e["channel"] == "wol" and e.get("valid") for e in log)
            # after waking, the remote works again (the hub reconnected with its stored token)
            seq = last_seq(log)
            await asyncio.sleep(0.3)
            r = await ph.key("down")
            assert r["status"] == "sent_unverified", r
            await asyncio.sleep(0.2)
            assert "KEY_DOWN" in keys_since(await st.sim_log(), seq)
            assert len((await st.sim_state())["paired_clients"]) == 1, "no second Allow prompt"


async def test_tv_off_at_hub_start_pairs_once_it_is_on():
    """Morning trap: the hub starts while the TV is off (no token yet). It must keep trying and
    raise the Allow prompt when the TV comes on, without a restart."""
    from _e2e_stack import wait_until
    async with running_stack(with_executor=False, sim_args=("--start-power", "standby"), wait_tv=False) as st:
        await wait_until(lambda: "keeps trying" in st.log_text("hub"), 15, "retry notice", st)
        assert (await st.sim_state())["paired_clients"] == []
        await st.sim_post("/_sim/power", {"state": "on"})
        await wait_until(lambda: "TV connected (token stored" in st.log_text("hub"), 15, "pairing after wake", st)
        assert (await st.sim_state())["paired_clients"] == ["RemoteTV Hub"]
        status, creds = await pair(st, code=st.pairing["code"])
        assert status == 200
        async with HubWS(st, creds["full_credential"]) as ph:
            r = await ph.tool("set_volume", level=33)
            assert r["status"] == "verified" and (await st.sim_state())["volume"] == 33, r


async def test_tv_refuses_pairing_hub_says_how_to_retry():
    from _e2e_stack import wait_until
    async with running_stack(with_executor=False, sim_args=("--pairing", "deny"), wait_tv=False) as st:
        await wait_until(lambda: "Type 'tv' + Enter here to ask again" in st.log_text("hub"), 15, "deny notice", st)
        status, creds = await pair(st, code=st.pairing["code"])   # the phone still pairs with the hub
        assert status == 200
        async with HubWS(st, creds["full_credential"]) as ph:
            r = await ph.key("down")
            assert r["status"] == "failed", r          # honest: nothing reached the TV
