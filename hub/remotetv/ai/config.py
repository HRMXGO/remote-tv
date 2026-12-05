"""Build an LLMPlanner from the `[ai]` table of the hub's config.toml.

Example (also in hub/remotetv/ai/config_snippet.toml):

    [ai]
    policy = "cloud_first"          # cloud_first | local_first | local_only | ordered
    deadline_s = 8.0

    [[ai.providers]]
    name = "haiku"
    kind = "anthropic"
    model = "claude-haiku-5-5"
    api_key_env = "ANTHROPIC_API_KEY"

    [[ai.providers]]
    name = "lan-llm"
    kind = "openai_compat"
    base_url = "http://127.0.0.1:11434/v1"
    model = "qwen3:8b"
    tool_choice = "auto"

    [ai.wake]                       # optional: the AI computer loads the model only while the remote is open
    url = "http://100.x.y.z:8090"   # its AI manager (remotetv/ai/wake.py)
    keepalive_s = 300
    timeout_s = 3
"""
from __future__ import annotations

from pathlib import Path
from typing import Any

from .planner import LLMPlanner
from .providers.anthropic import AnthropicProvider
from .providers.base import Provider
from .providers.mock import ScriptedProvider, request_text
from .providers.openai_compat import OpenAICompatProvider
from .validate import PathInfo
from .wake import AIWaker

_COMMON = {"name"}
_ANTHROPIC_KEYS = {"model", "base_url", "api_key_env", "auth_token_env", "max_tokens", "effort",
                   "tool_choice", "thinking", "strict", "allow_plaintext_key", "local"}
_OPENAI_KEYS = {"base_url", "model", "api_key_env", "strict", "tool_choice", "parallel", "sampling",
                "max_tokens", "extra_body", "allow_plaintext_key", "local"}


def _pick(entry: dict[str, Any], keys: set[str]) -> dict[str, Any]:
    unknown = set(entry) - keys - _COMMON - {"kind", "timeout_s", "fixtures"}
    if unknown:
        raise ValueError(f"ai provider {entry.get('name')!r}: unknown keys {sorted(unknown)}")
    return {k: v for k, v in entry.items() if k in keys | _COMMON}


def offline_provider(fixtures: str | Path | None = None, name: str = "offline") -> ScriptedProvider:
    """Answers utterances found in the eval set; asks otherwise. For demos without a model."""
    from .evals.harness import load_cases
    table = {}
    for case in load_cases(fixtures):
        exp = case.get("expect", {})
        if isinstance(case.get("mock"), list) and "mock_repair" not in case and ("end" in exp or "calls" in exp):
            table[case["text"].casefold().strip()] = [(c["name"], c["args"]) for c in case["mock"]]

    def script(user_msg: str, turn: int, transcript: list) -> Any:
        key = request_text(user_msg).casefold().strip()
        if key in table:
            return table[key]
        return [("ask_user", {"question": "The offline assistant doesn't know that one. "
                                          "Try a button, or configure an AI provider.", "options": []})]
    return ScriptedProvider(script, name=name, local=True)


def build_provider(entry: dict[str, Any]) -> Provider:
    kind = entry.get("kind")
    p: Provider
    if kind == "anthropic":
        p = AnthropicProvider(**_pick(entry, _ANTHROPIC_KEYS))
    elif kind == "openai_compat":
        p = OpenAICompatProvider(**_pick(entry, _OPENAI_KEYS))
    elif kind in ("mock", "offline"):
        p = offline_provider(entry.get("fixtures"), entry.get("name", "offline"))
    else:
        raise ValueError(f"unknown ai provider kind {kind!r}")
    p.timeout_s = float(entry["timeout_s"]) if entry.get("timeout_s") else None
    return p


_SHORTHAND = {"model", "base_url", "api_key_env", "timeout_s", "tool_choice", "strict", "effort",
              "thinking", "extra_body", "allow_plaintext_key", "max_tokens", "sampling", "parallel"}


def shorthand_providers(cfg: dict[str, Any]) -> list[dict[str, Any]]:
    """`[ai] provider = "anthropic" | "openai_compat" | "mock"` plus flat keys (model, base_url,
    api_key_env, ...) is shorthand for one `[[ai.providers]]` entry. Ignored when `providers` is set."""
    kind = cfg.get("provider")
    if cfg.get("providers") or not kind or kind in ("none", "off"):
        return []
    entry = {"name": str(kind), "kind": kind, **{k: v for k, v in cfg.items() if k in _SHORTHAND}}
    if kind != "anthropic":
        entry.pop("effort", None)
        entry.pop("thinking", None)
    if kind != "openai_compat":
        for k in ("sampling", "parallel", "extra_body"):
            entry.pop(k, None)
    if kind in ("mock", "offline"):
        entry = {"name": "offline", "kind": "mock"}
    return [entry]


_WAKE_KEYS = {"url", "keepalive_s", "timeout_s", "active_window_s"}


def build_waker(cfg: dict[str, Any] | None) -> AIWaker | None:
    """`[ai.wake]` -> AIWaker; absent -> None (the model is assumed to be always on)."""
    if cfg is None:
        return None
    if not isinstance(cfg, dict):
        raise ValueError("[ai.wake] must be a table")
    unknown = set(cfg) - _WAKE_KEYS
    if unknown:
        raise ValueError(f"[ai.wake]: unknown keys {sorted(unknown)}")
    url = cfg.get("url")
    if not isinstance(url, str) or not url.startswith(("http://", "https://")):
        raise ValueError("[ai.wake] url must be the AI manager's address, e.g. \"http://100.x.y.z:8090\"")
    keepalive_s, timeout_s = float(cfg.get("keepalive_s", 300)), float(cfg.get("timeout_s", 3))
    active_window_s = float(cfg.get("active_window_s", 1800))
    if keepalive_s <= 0 or timeout_s <= 0 or active_window_s <= 0:
        raise ValueError("[ai.wake] keepalive_s, timeout_s and active_window_s must be > 0")
    return AIWaker(url, keepalive_s=keepalive_s, timeout_s=timeout_s, active_window_s=active_window_s)


def build_planner(cfg: dict[str, Any] | None) -> LLMPlanner:
    cfg = dict(cfg or {})
    providers = [build_provider(e) for e in (cfg.get("providers") or shorthand_providers(cfg))]
    paths = [PathInfo(**p) for p in cfg.get("paths", [])]
    macros = [PathInfo(**{"kind": "macro", **m}) for m in cfg.get("macros", [])]
    return LLMPlanner(
        providers,
        policy=cfg.get("policy", "cloud_first"),
        deadline_s=float(cfg.get("deadline_s", 8.0)),
        max_turns=int(cfg.get("max_turns", 3)),
        inputs=tuple(cfg["inputs"]) if cfg.get("inputs") else None,
        paths=paths, macros=macros,
        app_aliases=cfg.get("app_aliases"),
        waker=build_waker(cfg.get("wake")),
    )
