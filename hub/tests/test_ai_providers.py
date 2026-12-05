"""AI lane: provider adapters against local fake servers (no real network)."""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import asyncio
import json

import pytest  # noqa: E402
from aiohttp import web  # noqa: E402

from remotetv.ai.providers.anthropic import API_VERSION, AnthropicProvider  # noqa: E402
from remotetv.ai.providers.base import ProviderError, ProviderReply, RawCall  # noqa: E402
from remotetv.ai.providers.openai_compat import OpenAICompatProvider, parse_response  # noqa: E402


def sse(events):
    return "".join(f"event: {e['type']}\ndata: {json.dumps(e)}\n\n" for e in events).encode()


def tool_stream(calls, stop="tool_use"):
    ev = [{"type": "message_start", "message": {"usage": {"input_tokens": 900}}}]
    for i, (cid, name, args) in enumerate(calls):
        raw = json.dumps(args)
        ev.append({"type": "content_block_start", "index": i,
                   "content_block": {"type": "tool_use", "id": cid, "name": name, "input": {}}})
        for j in range(0, len(raw), 7):   # split JSON across deltas
            ev.append({"type": "content_block_delta", "index": i,
                       "delta": {"type": "input_json_delta", "partial_json": raw[j:j + 7]}})
        ev.append({"type": "content_block_stop", "index": i})
    ev.append({"type": "message_delta", "delta": {"stop_reason": stop}, "usage": {"output_tokens": 30}})
    ev.append({"type": "message_stop"})
    return sse(ev)


async def serve(handler_map):
    app = web.Application()
    for path, h in handler_map.items():
        app.router.add_post(path, h)
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    return runner, f"http://127.0.0.1:{port}"


def run(coro):
    return asyncio.run(coro)


def test_anthropic_haiku_request_and_stream_parse():
    seen = {}

    async def handler(req):
        seen["headers"] = dict(req.headers)
        seen["body"] = await req.json()
        body = tool_stream([("tu_1", "power", {"state": "on"}),
                            ("tu_2", "launch_app", {"app": "Netflix", "content": None})])
        return web.Response(body=body, content_type="text/event-stream")

    async def go():
        runner, url = await serve({"/v1/messages": handler})
        p = AnthropicProvider(model="claude-haiku-5-5", base_url=url, api_key="test-key")
        try:
            return await p.complete("SYS", [{"role": "user", "text": "hi"}], timeout=5)
        finally:
            await p.close()
            await runner.cleanup()

    r = run(go())
    assert [(c.name, c.args) for c in r.calls] == [("power", {"state": "on"}),
                                                    ("launch_app", {"app": "Netflix", "content": None})]
    assert r.stop_reason == "tool_use" and r.ttft_ms is not None
    b = seen["body"]
    assert seen["headers"]["anthropic-version"] == API_VERSION
    assert seen["headers"]["x-api-key"] == "test-key"
    assert b["model"] == "claude-haiku-5-5" and b["stream"] is True
    assert b["tool_choice"] == {"type": "any"}
    assert b["thinking"] == {"type": "disabled"}
    assert b["output_config"] == {"effort": "low"}
    for k in ("temperature", "top_p", "top_k"):
        assert k not in b
    assert all(t["strict"] for t in b["tools"]) and len(b["tools"]) == 16
    assert b["system"][0]["text"] == "SYS"


def test_anthropic_model_settings():
    s = AnthropicProvider(model="claude-sonnet-5-5", api_key="k").build_body("S", [{"role": "user", "text": "x"}])
    assert s["tool_choice"] == {"type": "auto"} and s["thinking"] == {"type": "between_tools"}
    o = AnthropicProvider(model="claude-opus-5-5", api_key="k").build_body("S", [{"role": "user", "text": "x"}])
    assert o["tool_choice"] == {"type": "auto"} and "thinking" not in o
    assert o["output_config"] == {"effort": "low"}


def test_anthropic_repair_transcript_shape():
    p = AnthropicProvider(api_key="k")
    reply = ProviderReply(calls=[RawCall("tu_1", "set_volume", {"level": "25"})],
                          raw_assistant=[{"type": "tool_use", "id": "tu_1", "name": "set_volume",
                                          "input": {"level": "25"}}])
    body = p.build_body("S", [{"role": "user", "text": "x"}, {"role": "assistant", "reply": reply},
                              {"role": "tool_results", "results": [("tu_1", "bad", True)]}])
    m = body["messages"]
    assert [x["role"] for x in m] == ["user", "assistant", "user"]
    assert m[2]["content"][0] == {"type": "tool_result", "tool_use_id": "tu_1", "content": "bad",
                                  "is_error": True}


@pytest.mark.parametrize("status,stream,kind", [
    (529, None, "http"),
    (200, "refusal", "refusal"),
])
def test_anthropic_errors(status, stream, kind):
    async def handler(req):
        if status != 200:
            return web.Response(status=status, text='{"type":"error"}')
        return web.Response(body=tool_stream([], stop=stream), content_type="text/event-stream")

    async def go():
        runner, url = await serve({"/v1/messages": handler})
        p = AnthropicProvider(base_url=url, api_key="k")
        try:
            await p.complete("S", [{"role": "user", "text": "x"}], timeout=5)
        finally:
            await p.close()
            await runner.cleanup()

    with pytest.raises(ProviderError) as e:
        run(go())
    assert e.value.kind == kind


def test_anthropic_timeout():
    async def handler(req):
        await asyncio.sleep(2)
        return web.Response(text="late")

    async def go():
        runner, url = await serve({"/v1/messages": handler})
        p = AnthropicProvider(base_url=url, api_key="k")
        try:
            await p.complete("S", [{"role": "user", "text": "x"}], timeout=0.2)
        finally:
            await p.close()
            await runner.cleanup()

    with pytest.raises(ProviderError) as e:
        run(go())
    assert e.value.kind == "timeout"


def test_anthropic_missing_key(monkeypatch):
    monkeypatch.delenv("ANTHROPIC_API_KEY", raising=False)
    p = AnthropicProvider()
    with pytest.raises(ProviderError) as e:
        run(p.complete("S", [{"role": "user", "text": "x"}], timeout=1))
    assert e.value.kind == "config"


def test_plaintext_guard():
    p = AnthropicProvider(base_url="http://192.168.1.50:8000", api_key="k")
    with pytest.raises(ProviderError) as e:
        run(p.complete("S", [{"role": "user", "text": "x"}], timeout=1))
    assert e.value.kind == "config"
    o = OpenAICompatProvider(base_url="http://192.168.1.50:8000/v1", model="m", api_key="k")
    with pytest.raises(ProviderError):
        o._headers()
    # keyless LAN server and loopback-with-key are allowed
    OpenAICompatProvider(base_url="http://192.168.1.50:8000/v1", model="m")._headers()
    OpenAICompatProvider(base_url="http://127.0.0.1:8000/v1", model="m", api_key="k")._headers()
    OpenAICompatProvider(base_url="http://10.0.0.2/v1", model="m", api_key="k", allow_plaintext_key=True)._headers()


def test_openai_compat_roundtrip():
    seen = {}

    async def handler(req):
        seen["body"] = await req.json()
        return web.json_response({"choices": [{"finish_reason": "tool_calls", "message": {
            "content": None, "tool_calls": [{"id": "c1", "type": "function", "function": {
                "name": "set_volume", "arguments": "{\"level\": 30}"}}]}}]})

    async def go():
        runner, url = await serve({"/v1/chat/completions": handler})
        p = OpenAICompatProvider(base_url=url + "/v1", model="qwen3:8b", tool_choice=None,
                                 extra_body={"chat_template_kwargs": {"enable_thinking": False}})
        try:
            return await p.complete("SYS", [{"role": "user", "text": "vol 30"}], timeout=5)
        finally:
            await p.close()
            await runner.cleanup()

    r = run(go())
    assert [(c.name, c.args) for c in r.calls] == [("set_volume", {"level": 30})]
    b = seen["body"]
    assert "tool_choice" not in b and b["temperature"] == 0
    assert b["chat_template_kwargs"] == {"enable_thinking": False}
    assert b["messages"][0] == {"role": "system", "content": "SYS"}
    assert b["tools"][0]["type"] == "function"


def test_openai_parse_lenient_text_call_and_bad_json():
    r = parse_response({"choices": [{"message": {"content": '{"name": "power", "arguments": {"state": "off"}}'}}]})
    assert r.calls[0].name == "power" and r.calls[0].args == {"state": "off"}
    r = parse_response({"choices": [{"message": {"tool_calls": [
        {"id": "x", "function": {"name": "power", "arguments": "{bad"}}]}}]})
    assert r.calls[0].args is None and r.calls[0].parse_error
    with pytest.raises(ProviderError):
        parse_response({"oops": 1})
