"""OpenAI-compatible chat-completions adapter: vLLM, llama.cpp, Ollama, LM Studio (plan 6.10).

Servers differ, so behaviour is driven by capability flags in the provider entry:
  strict        send `strict: true` on function definitions (vLLM honours it)
  tool_choice   "required" | "auto" | "omit" (not sent; Ollama does not support it)
  parallel      send parallel_tool_calls=true
  sampling      send temperature=0 (set false for servers/models that reject it)
  extra_body    merged into the request, e.g. {"chat_template_kwargs": {"enable_thinking": false}}
                or {"reasoning_effort": "low"} to turn reasoning down
Non-streaming: a cancelled task closes the connection, which is all the plan needs here.
"""
from __future__ import annotations

import asyncio
import json
import time
import uuid
from typing import Any

import aiohttp

from .. import schema
from .base import Provider, ProviderError, ProviderReply, RawCall, Turn, env_secret, plaintext_guard


class OpenAICompatProvider(Provider):
    def __init__(self, *, name: str = "local", base_url: str, model: str,
                 api_key_env: str | None = None, api_key: str | None = None,
                 strict: bool = False, tool_choice: str | None = "auto", parallel: bool = False,
                 sampling: bool = True, max_tokens: int = 1024, extra_body: dict[str, Any] | None = None,
                 allow_plaintext_key: bool = False, local: bool = True,
                 session: aiohttp.ClientSession | None = None) -> None:
        self.name = name
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.api_key_env = api_key_env
        self._api_key = api_key
        self.strict = strict
        self.tool_choice = None if tool_choice in ("omit", "") else tool_choice
        self.parallel = parallel
        self.sampling = sampling
        self.max_tokens = max_tokens
        self.extra_body = dict(extra_body or {})
        self.allow_plaintext_key = allow_plaintext_key
        self.local = local
        self._session = session
        self._own_session = session is None
        self._tools = schema.openai_tools(strict=strict)

    def _headers(self) -> dict[str, str]:
        h = {"content-type": "application/json"}
        key = self._api_key or env_secret(self.api_key_env)
        plaintext_guard(self.base_url, bool(key), self.allow_plaintext_key)
        if key:
            h["authorization"] = f"Bearer {key}"
        return h

    def _messages(self, system: str, transcript: list[Turn]) -> list[dict[str, Any]]:
        msgs: list[dict[str, Any]] = [{"role": "system", "content": system}]
        for t in transcript:
            if t["role"] == "user":
                msgs.append({"role": "user", "content": t["text"]})
            elif t["role"] == "assistant":
                r = t["reply"]
                m: dict[str, Any] = {"role": "assistant", "content": r.text or None}
                if r.calls:
                    m["tool_calls"] = [{
                        "id": c.id, "type": "function",
                        "function": {"name": c.name, "arguments": json.dumps(c.args or {})},
                    } for c in r.calls]
                msgs.append(m)
            elif t["role"] == "tool_results":
                for cid, content, _err in t["results"]:
                    msgs.append({"role": "tool", "tool_call_id": cid, "content": content})
                if t.get("text"):
                    msgs.append({"role": "user", "content": t["text"]})
        return msgs

    def build_body(self, system: str, transcript: list[Turn]) -> dict[str, Any]:
        body: dict[str, Any] = {
            "model": self.model,
            "messages": self._messages(system, transcript),
            "tools": self._tools,
            "max_tokens": self.max_tokens,
            "stream": False,
        }
        if self.tool_choice:
            body["tool_choice"] = self.tool_choice
        if self.parallel:
            body["parallel_tool_calls"] = True
        if self.sampling:
            body["temperature"] = 0
        body.update(self.extra_body)
        return body

    async def _sess(self) -> aiohttp.ClientSession:
        if self._session is None or self._session.closed:
            self._session = aiohttp.ClientSession()
            self._own_session = True
        return self._session

    async def close(self) -> None:
        if self._own_session and self._session is not None and not self._session.closed:
            await self._session.close()

    async def complete(self, system: str, transcript: list[Turn], *, timeout: float) -> ProviderReply:
        headers = self._headers()
        body = self.build_body(system, transcript)
        sess = await self._sess()
        t0 = time.monotonic()
        try:
            async with asyncio.timeout(timeout):
                async with sess.post(f"{self.base_url}/chat/completions", json=body, headers=headers) as resp:
                    if resp.status != 200:
                        txt = (await resp.text())[:500]
                        raise ProviderError(f"{self.name}: HTTP {resp.status}: {txt}", kind="http")
                    data = await resp.json(content_type=None)
        except TimeoutError as e:
            raise ProviderError(f"{self.name}: timed out after {timeout:.1f}s", kind="timeout") from e
        except aiohttp.ClientError as e:
            raise ProviderError(f"{self.name}: {e!r}", kind="error") from e
        except json.JSONDecodeError as e:
            raise ProviderError(f"{self.name}: invalid JSON response", kind="http") from e
        ms = (time.monotonic() - t0) * 1000
        return parse_response(data, ms)


def _parse_args(raw: Any) -> tuple[dict[str, Any] | None, str | None]:
    if isinstance(raw, dict):
        return raw, None
    try:
        v = json.loads(raw or "{}")
    except (json.JSONDecodeError, TypeError) as e:
        return None, f"invalid JSON arguments: {e}"
    return (v, None) if isinstance(v, dict) else (None, "arguments are not an object")


def _calls_from_text(text: str) -> list[RawCall]:
    """Lenient fallback: some local servers emit the call as JSON text."""
    s = text.strip()
    if s.startswith("```"):
        s = s.strip("`")
        s = s[s.find("\n") + 1:] if "\n" in s else s
    try:
        v = json.loads(s)
    except json.JSONDecodeError:
        return []
    items = v if isinstance(v, list) else [v]
    out = []
    for it in items:
        if isinstance(it, dict) and isinstance(it.get("name"), str) and it["name"] in schema.TOOLS:
            args, err = _parse_args(it.get("arguments", it.get("parameters", {})))
            out.append(RawCall(id=f"call_{uuid.uuid4().hex[:8]}", name=it["name"], args=args, parse_error=err))
    return out


def parse_response(data: dict[str, Any], total_ms: float = 0.0) -> ProviderReply:
    try:
        choice = data["choices"][0]
        msg = choice.get("message") or {}
    except (KeyError, IndexError, TypeError) as e:
        raise ProviderError("malformed chat-completions response", kind="http") from e
    reply = ProviderReply(text=msg.get("content") or "", stop_reason=choice.get("finish_reason"),
                          total_ms=total_ms, usage=data.get("usage") or {})
    for tc in msg.get("tool_calls") or []:
        fn = tc.get("function") or {}
        args, err = _parse_args(fn.get("arguments"))
        reply.calls.append(RawCall(id=tc.get("id") or f"call_{uuid.uuid4().hex[:8]}",
                                   name=fn.get("name", ""), args=args, parse_error=err))
    if not reply.calls and reply.text:
        reply.calls = _calls_from_text(reply.text)
        if reply.calls:
            reply.text = ""
    return reply
