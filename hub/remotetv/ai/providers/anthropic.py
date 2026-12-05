"""Native Anthropic Messages API adapter over plain aiohttp, streamed (plan 6.10).

Per-model settings (plan 6.10 table):
  claude-haiku-5-5   forced tool_choice "any", thinking disabled, effort low
  claude-sonnet-5-5  tool_choice auto (forced is rejected), thinking "between_tools", effort low
  claude-opus-5-5    tool_choice auto, thinking cannot be disabled (omitted), effort low
No sampling parameters are ever sent. A text-only reply is a validation failure
(handled by the planner); stop_reason "refusal" is a provider failure.
"""
from __future__ import annotations

import asyncio
import json
import time
from typing import Any

import aiohttp

from .. import schema
from .base import Provider, ProviderError, ProviderReply, RawCall, Turn, env_secret, plaintext_guard

API_VERSION = "2026-10-21"
DEFAULT_BASE = "https://api.anthropic.com"
DEFAULT_MODEL = "claude-haiku-5-5"


def model_defaults(model: str) -> dict[str, Any]:
    if model.startswith("claude-haiku-5"):
        return {"tool_choice": {"type": "any"}, "thinking": {"type": "disabled"}, "effort": "low"}
    if model.startswith("claude-sonnet-5-5"):
        return {"tool_choice": {"type": "auto"}, "thinking": {"type": "between_tools"}, "effort": "low"}
    if model.startswith(("claude-opus-5", "claude-fable", "claude-mythos")):
        return {"tool_choice": {"type": "auto"}, "thinking": None, "effort": "low"}
    return {"tool_choice": {"type": "auto"}, "thinking": None, "effort": None}


class AnthropicProvider(Provider):
    def __init__(self, *, name: str = "anthropic", model: str = DEFAULT_MODEL,
                 base_url: str = DEFAULT_BASE, api_key_env: str | None = "ANTHROPIC_API_KEY",
                 auth_token_env: str | None = None, api_key: str | None = None,
                 max_tokens: int | None = None, effort: str | None = "default",
                 tool_choice: dict[str, Any] | str | None = "default",
                 thinking: dict[str, Any] | str | None = "default",
                 strict: bool = True, allow_plaintext_key: bool = False,
                 session: aiohttp.ClientSession | None = None, local: bool = False) -> None:
        self.name = name
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.api_key_env = api_key_env
        self.auth_token_env = auth_token_env
        self._api_key = api_key
        d = model_defaults(model)
        self.effort = d["effort"] if effort == "default" else effort
        self.tool_choice = d["tool_choice"] if tool_choice == "default" else tool_choice
        if isinstance(self.tool_choice, str):
            self.tool_choice = {"type": self.tool_choice}
        self.thinking = d["thinking"] if thinking == "default" else thinking
        if isinstance(self.thinking, str):
            self.thinking = {"type": self.thinking}
        self.max_tokens = max_tokens or (1024 if self.thinking and self.thinking.get("type") == "disabled" else 4096)
        self.strict = strict
        self.allow_plaintext_key = allow_plaintext_key
        self.local = local
        self._session = session
        self._own_session = session is None
        self._tools = schema.anthropic_tools(strict=strict)

    # -- request building -------------------------------------------------
    def _headers(self) -> dict[str, str]:
        h = {"anthropic-version": API_VERSION, "content-type": "application/json"}
        key = self._api_key or env_secret(self.api_key_env)
        token = env_secret(self.auth_token_env)
        if key:
            h["x-api-key"] = key
        elif token:
            h["authorization"] = f"Bearer {token}"
        else:
            raise ProviderError(f"{self.name}: no API key (set {self.api_key_env or self.auth_token_env})",
                                kind="config")
        plaintext_guard(self.base_url, True, self.allow_plaintext_key)
        return h

    def _messages(self, transcript: list[Turn]) -> list[dict[str, Any]]:
        msgs: list[dict[str, Any]] = []
        for t in transcript:
            if t["role"] == "user":
                msgs.append({"role": "user", "content": t["text"]})
            elif t["role"] == "assistant":
                r = t["reply"]
                content = r.raw_assistant
                if content is None:
                    content = ([{"type": "text", "text": r.text}] if r.text else []) + [
                        {"type": "tool_use", "id": c.id, "name": c.name, "input": c.args or {}}
                        for c in r.calls]
                msgs.append({"role": "assistant", "content": content})
            elif t["role"] == "tool_results":
                blocks: list[dict[str, Any]] = [
                    {"type": "tool_result", "tool_use_id": cid, "content": content, "is_error": err}
                    for cid, content, err in t["results"]]
                if t.get("text"):
                    blocks.append({"type": "text", "text": t["text"]})
                msgs.append({"role": "user", "content": blocks})
        return msgs

    def build_body(self, system: str, transcript: list[Turn]) -> dict[str, Any]:
        body: dict[str, Any] = {
            "model": self.model,
            "max_tokens": self.max_tokens,
            "stream": True,
            "tools": self._tools,
            "system": [{"type": "text", "text": system, "cache_control": {"type": "ephemeral"}}],
            "messages": self._messages(transcript),
        }
        if self.tool_choice:
            body["tool_choice"] = self.tool_choice
        if self.thinking:
            body["thinking"] = self.thinking
        if self.effort:
            body["output_config"] = {"effort": self.effort}
        return body

    # -- transport --------------------------------------------------------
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
                async with sess.post(f"{self.base_url}/v1/messages", json=body, headers=headers) as resp:
                    if resp.status != 200:
                        txt = (await resp.text())[:500]
                        raise ProviderError(f"{self.name}: HTTP {resp.status}: {txt}", kind="http")
                    reply = await self._read_stream(resp, t0)
        except TimeoutError as e:
            raise ProviderError(f"{self.name}: timed out after {timeout:.1f}s", kind="timeout") from e
        except aiohttp.ClientError as e:
            raise ProviderError(f"{self.name}: {e!r}", kind="error") from e
        reply.total_ms = (time.monotonic() - t0) * 1000
        if reply.stop_reason == "refusal":
            raise ProviderError(f"{self.name}: model refused", kind="refusal")
        return reply

    async def _read_stream(self, resp: aiohttp.ClientResponse, t0: float) -> ProviderReply:
        reply = ProviderReply()
        blocks: dict[int, dict[str, Any]] = {}
        json_buf: dict[int, str] = {}
        async for raw in resp.content:
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if not data:
                continue
            try:
                ev = json.loads(data)
            except json.JSONDecodeError:
                continue
            et = ev.get("type")
            if reply.ttft_ms is None and et in ("content_block_start", "content_block_delta"):
                reply.ttft_ms = (time.monotonic() - t0) * 1000
            if et == "message_start":
                reply.usage.update(ev.get("message", {}).get("usage", {}) or {})
            elif et == "content_block_start":
                idx = ev["index"]
                blocks[idx] = dict(ev["content_block"])
                json_buf[idx] = ""
            elif et == "content_block_delta":
                idx, d = ev["index"], ev["delta"]
                b = blocks.setdefault(idx, {"type": "text", "text": ""})
                dt = d.get("type")
                if dt == "input_json_delta":
                    json_buf[idx] = json_buf.get(idx, "") + d.get("partial_json", "")
                elif dt == "text_delta":
                    b["text"] = b.get("text", "") + d.get("text", "")
                elif dt == "thinking_delta":
                    b["thinking"] = b.get("thinking", "") + d.get("thinking", "")
                elif dt == "signature_delta":
                    b["signature"] = b.get("signature", "") + d.get("signature", "")
            elif et == "message_delta":
                reply.stop_reason = (ev.get("delta") or {}).get("stop_reason") or reply.stop_reason
                reply.usage.update(ev.get("usage") or {})
            elif et == "error":
                err = ev.get("error") or {}
                raise ProviderError(f"{self.name}: stream error {err.get('type')}: {err.get('message')}",
                                    kind="http")
        content: list[dict[str, Any]] = []
        for idx in sorted(blocks):
            b = blocks[idx]
            if b.get("type") == "tool_use":
                raw_json = json_buf.get(idx, "")
                try:
                    args = json.loads(raw_json) if raw_json.strip() else (b.get("input") or {})
                    perr = None if isinstance(args, dict) else "tool input is not an object"
                except json.JSONDecodeError as e:
                    args, perr = None, f"invalid JSON in tool input: {e}"
                if perr:
                    args = None
                reply.calls.append(RawCall(id=b["id"], name=b["name"], args=args, parse_error=perr))
                b = {**b, "input": args if isinstance(args, dict) else {}}
            elif b.get("type") == "text":
                reply.text += b.get("text", "")
            content.append(b)
        reply.raw_assistant = content
        return reply
