# Domain Audit: AI Layer & Command Intelligence (`ai_layer`)

- **Date:** 2026-12-04
- **Domain:** Natural-language intent parsing, deterministic fast path, TV tool schema, blind-navigation reasoning, cloud + local OpenAI-compatible providers (RTX PRO 5000 & DGX Spark / LM Link), latency engineering, safety guardrails, and offline evals
- **Status:** Feasibility & domain audit

---

## 1. Scope

Design the intelligence layer ("Brain") that converts natural-language voice transcripts and typed commands into safe, low-latency TV control actions, supporting both **cloud LLMs** and **local/self-hosted models** over an OpenAI-compatible interface (`LM Link` / LAN inference servers), while meeting an interactive sub-second feel.

---

## 2. Sources Consulted

- **LM Studio, `llmster` / `lms` Headless Daemon & LM Link Documentation** (`lmstudio.ai`, NVIDIA DGX Spark guides): OpenAI-compatible `/v1/chat/completions` native tool-calling support, `llama.cpp` Blackwell CUDA backend, end-to-end encrypted Tailscale-based **LM Link** tunneling for remote/LAN access to local GPU nodes.
- **NVIDIA DGX Spark (GB10) & RTX PRO 5000 Blackwell Specifications & Benchmarks** (`nvidia.com`, `dendro-logic.com`, `datarootlabs.com`, `flopper.io`):
  - **DGX Spark (GB10):** 64/128 GB unified LPDDR5X at **273 GB/s** bandwidth (~1 PFLOP FP4 sparse). Single-stream decode is strictly memory-bandwidth-bound: 70B FP8 yields only **~2.7–5 tok/s** (too slow for interactive remote control!), whereas 3B–8B quantized (Q4/NVFP4) or small-active-parameter MoE models (e.g., 3B active params) fit comfortably and decode rapidly (~45–100+ tok/s, `[UNVERIFIED]` exact tok/s per specific model build — must benchmark in spike).
  - **RTX PRO 5000 Blackwell:** 48 GB or 72 GB ECC GDDR7 at **~1.3 TB/s** bandwidth (~4.7× DGX Spark single-stream decode speed), enabling sub-300 ms tool-call decode even on 7B–14B/32B models.
- **OpenAI Chat Completions Tool Calling / Structured Outputs Specification** (`platform.openai.com`): `tools` array with JSON Schema `strict: true` (where supported), `tool_choice`, parallel tool calls, and OpenAI-compatible conventions shared by vLLM, llama.cpp server, LM Studio, Ollama, Gemini OpenAI compatibility layer, and LiteLLM/Anthropic adapters.

---

## 3. Current State of the Art and Constraints

### 3.1 The Latency Reality Check (Hardware Physics)

An interactive TV remote feels "broken" if saying *"mute"* or *"volume down"* takes > 1 second, and feels sluggish if *"open YouTube and search for tiny desk"* takes > 2 seconds.

| Pipeline Stage | Tier 1: Deterministic Fast Path | Tier 2: Local LLM (RTX PRO 5000, 7–8B) | Tier 2: Local LLM (DGX Spark GB10, 4–8B / small MoE) | Tier 2: Cloud LLM (Fast tier: e.g., Gemini Flash-Lite / GPT-4.1-mini / Haiku) |
| :--- | :--- | :--- | :--- | :--- |
| Audio end-of-speech -> final transcript (on-device PTT) | 80–180 ms | 80–180 ms | 80–180 ms | 80–180 ms |
| Phone -> Brain transport (LAN `wss://`) | 10–25 ms | 10–25 ms | 10–25 ms | 10–25 ms |
| Brain -> LLM network hop | 0 ms | 2–10 ms (LAN) / 15–35 ms (LM Link) | 2–10 ms (LAN) / 15–35 ms (LM Link) | 40–150 ms (WAN TLS) |
| Intent resolution / LLM inference (30–45 output tokens, KV-cached prefix, **no CoT/thinking tokens**) | **< 5 ms** | **150–320 ms** | **250–550 ms** | **350–800 ms** |
| First TV command execution (WS `:8002` / UPnP `:9197`) | 35–90 ms | 35–90 ms | 35–90 ms | 35–90 ms |
| **Total End-of-Speech -> TV First Reaction (p50 / p95)** | **~200 ms / ≤ 450 ms** | **~380 ms / ≤ 900 ms** | **~500 ms / ≤ 1,200 ms** | **~700 ms / ≤ 1,600 ms** |

**Critical Anti-Patterns to Prevent:**
1. **Using a 70B dense model on DGX Spark for TV remote calls:** At 273 GB/s memory bandwidth (~3–5 tok/s), a 40-token tool call takes **8–13 seconds** — utterly unacceptable for interactive control! **Model selection must be bandwidth-aware**: deploy **3B–8B dense or small-active-parameter MoE (≤ 4B active)** on DGX Spark, and **7B–14B dense (or small MoE)** on RTX PRO 5000.
2. **Leaving chain-of-thought / "thinking mode" enabled:** Reasoning models (Qwen3 thinking mode, Gemini thinking > 0, o-series) generate 200–1,000 hidden reasoning tokens before emitting a 25-token tool call, adding 2–10 s of dead latency. **Thinking MUST be explicitly disabled** for TV tool calling.
3. **Cache-busting system prompts:** Injecting volatile timestamps or random request IDs into the system prompt destroys KV prefix caching in llama.cpp / LM Studio / vLLM / OpenAI / Anthropic, forcing full 800-token prompt prefill on every request! Keep the system prompt + tool definitions **100% byte-identical** across turns; place dynamic TV state (volume, power, active app, timestamp) ONLY in the final user/context message.
4. **Routing trivial commands to an LLM:** "Pause", "mute", "volume up", "volume 25", "open Netflix", "HDMI 2", "turn off" account for **~70–80% of daily remote usage**. Sending these to an LLM wastes latency, GPU power, and cloud cost — and introduces non-deterministic errors!

### 3.2 Two-Stage Resolution: Deterministic Fast Path + LLM Router

1. **Stage 1 — Deterministic Fast Path (< 5 ms, runs locally on Brain — and optionally mirrored on iOS for Tier 0 preview):**
   - Normalized transcript preprocessing (lowercase, strip filler words: "hey", "please", "can you", "the tv", convert spoken numbers `"twenty five"` -> `25`).
   - Exact & regex/grammar rules covering:
     - **Power:** `turn on`, `power on`, `wake up`, `turn off`, `power off`, `art mode`, `shut down completely`
     - **Volume / Mute:** `mute`, `unmute`, `volume up/down [by N]`, `louder/quieter`, `set volume [to] N` (with safety cap!), `volume N`
     - **Playback:** `play`, `pause`, `resume`, `stop`, `fast forward`, `rewind`, `skip`, `next`, `previous`
     - **Navigation:** `home`, `back`, `exit`, `up/down/left/right [N times]`, `select/ok/enter`, `menu`, `settings`, `captions/subtitles`
     - **Apps & Inputs (dynamic alias table synced from TV profile):** `open/launch/watch <app_alias>` (fuzzy match Levenshtein ≤ 1 against installed app catalog: Netflix, YouTube, Hulu, Prime Video, Disney+, Apple TV, etc.), `switch to <input_alias>` (`HDMI 1..4`, `"PlayStation"` -> `hdmi2`, `"Apple TV"` -> `hdmi1`)
     - **Recorded Macros:** exact or high-confidence match against user's "Teach Once" macros (`"game mode"`, `"movie night"`).
   - **Strict Escalation Rule (Never False-Positive!):** If the utterance contains **conjunctions/multi-intent markers** (`"and"`, `"then"`, `"also"`, `"search for"`, `"find"`, `"play <title>"`, `"something"`), negations/conditionals (`"unless"`, `"don't"`), or unrecognized trailing words, the fast path **immediately abdicates (`NO_MATCH`)** and escalates cleanly to the LLM! Example: `"open YouTube"` -> Fast Path (3 ms); `"open YouTube and search for Rick Beato"` -> LLM Path!

2. **Stage 2 — LLM Tool-Calling Path (OpenAI-Compatible Provider Abstraction):**
   - Single `LLMProvider` interface targeting OpenAI-compatible `POST /v1/chat/completions` (`base_url`, `api_key`, `model`, `timeout_ms`, `extra_body`, `supports_strict_tools`, `supports_parallel_tool_calls`).
   - Works out-of-the-box with:
     - **Local LAN / LM Link:** LM Studio (`http://<host>:1234/v1` or LM Link tunnel), vLLM (`:8000/v1`), `llama-server` (`:8080/v1`), Ollama (`:11434/v1`).
     - **Cloud:** OpenAI API, Google Gemini (OpenAI-compat endpoint), Anthropic (thin adapter or OpenAI-compat proxy), OpenRouter.
   - **Provider Health & Fallback Policy:** Configurable failover (e.g., primary = RTX PRO 5000 LAN -> fallback 1 = DGX Spark via LM Link -> fallback 2 = Cloud API ONLY IF user opted in to cloud fallback, otherwise fail closed with local privacy preserved + offer fast-path/D-pad!).

### 3.3 Blind Navigation & Safety Guardrails

Because the AI **cannot see the TV screen**, unconstrained LLM tool calls are hazardous (an LLM guessing `press_key(DOWN)` 7 times + `ENTER` inside Settings can trigger Factory Reset, unpair Bluetooth, or wipe accounts!).
- **Hard Architectural Guardrails (Enforced in Brain Executor Policy, NOT just prompt text!):**
  1. **Closed Key Enum:** `press_keys` only accepts a curated enum of safe keys (max 10 keys per single tool call; blocked keys like `KEY_FACTORY` / service-menu codes are impossible to emit).
  2. **Volume Blast Clamp:** `set_volume(level)` rejects or requires explicit user confirmation for sudden jumps > +20 above current volume or absolute volume > 60 (configurable threshold, e.g., prevents ASR mishearing `"volume to 15"` as `"volume to 50"` from blowing out speakers at midnight!).
  3. **Macro-Only Settings Navigation:** The LLM cannot invent speculative multi-level Settings D-pad chains from scratch. To change a TV setting, it must either: (a) call a direct tool (`toggle_captions`, `switch_input`), (b) invoke a verified profile/user macro via `run_macro(macro_id)`, or (c) open the safe anchor (`navigate_menu(section="settings")`) and return a concise spoken/text prompt asking the user to guide or teach the shortcut once!
  4. **Multi-Step Execution Plan & Cancellation:** When the LLM returns a sequence (e.g., `power(on)` -> `wait(3000)` -> `launch_app("youtube")` -> `type_text("tiny desk")`), the Brain validates the entire plan, streams step progress to the iOS app, and honors immediate client `Cancel` interrupts (e.g., if user taps Cancel mid-macro).
  5. **No Silent Fabrication:** If the user asks *"play Stranger Things on Netflix"* and no direct deep-link content-search API exists on Samsung Tizen for Netflix, the AI launches Netflix (and optionally navigates to Search if a verified macro exists) and **honestly tells the user** *"Opened Netflix — direct in-app playback isn't supported on Samsung TVs yet; tap Search or use the trackpad"* rather than hallucinating fake success!

---

## 4. Required Design Elements

1. **Minimal, Strictly Typed Tool Schema (11 Tools):**
   - `power(action: "on" | "off" | "art_mode" | "full_off")`
   - `set_volume(level: int[0..100])`
   - `adjust_volume(delta: int[-20..20])`
   - `set_mute(muted: bool | "toggle")`
   - `switch_input(input_id: enum_from_profile)`
   - `launch_app(app_id: enum_from_catalog)`
   - `list_apps()` (read-only)
   - `media_control(action: "play" | "pause" | "play_pause" | "stop" | "rewind" | "fast_forward" | "next" | "previous")`
   - `type_text(text: str[max 120], submit: bool)`
   - `press_keys(keys: list[SafeKeyEnum, max 10], delay_ms: int[80..1000])`
   - `run_macro(macro_id: enum_from_macros)`
   - `navigate_menu(section: "home" | "settings" | "source" | "guide" | "info")`
   - `get_state()` (read-only)
   *(13 small, orthogonal tools — compact enough to keep the full tool-schema prompt under **~750 tokens**, preserving KV cache and fast prefill!)*
2. **Dynamic Context Injection (Cache-Friendly):**
   - System message (static, KV-cached): concise rules + safety constraints + blind-TV honesty rule.
   - User turn prefix (dynamic): compact JSON snapshot (`power`, `volume`, `muted`, `active_input`, `active_app`, `installed_app_aliases`, `input_aliases`, `available_macros`, `capabilities`).
3. **Structured Output Fallback Parser:**
   - Primary: native OpenAI `tool_calls` with `strict: true` (or grammar-constrained JSON in llama.cpp/LM Studio).
   - Fallback (for local models whose template emits JSON inside `content`): deterministic JSON extractor + Pydantic/JSON-Schema validator + single fast repair/retry or clean error back to user.
4. **Offline AI Command Eval Harness:**
   - Curated golden eval dataset (**≥ 120 test utterances** across 10 categories: fast-path single commands, multi-step chains, fuzzy/noisy ASR transcripts, ambiguous requests, unsupported content deep-links, unsafe volume blasts, blind settings requests, Frame TV art-mode nuances, prompt-injection attempts via hostile app names, and non-TV chit-chat).
   - Automated runner scoring every candidate model (local RTX PRO 5000, local DGX Spark, cloud models) on: **Tool Exact Match ≥ 95%**, **JSON Schema Validity ≥ 99.5%**, **Unsafe Action Rejection = 100%**, **Fast-Path Hit Rate ≥ 70%**, and **Latency p50/p95**.

---

## 5. First-Degree Consequences

- ~70–80% of everyday TV commands bypass the LLM entirely and hit **sub-450 ms p95** latency regardless of whether cloud AI or local AI is configured.
- Any OpenAI-compatible server (LM Studio + LM Link, vLLM, llama.cpp, OpenAI, Gemini) plugs into the exact same Brain code via configuration only.
- Policy enforcement in Brain code (volume clamp, key enum, macro-only deep settings) ensures a flaky small local model cannot do physical or UI harm.

---

## 6. Second-Degree Consequences

- **Compatibility:** OpenAI-compatible servers vary subtly in `tool_choice: "required"`, `strict: true`, parallel tool calls, and `reasoning_effort` / thinking-disable parameters! The provider adapter needs per-backend capability flags (`provider_quirks`: e.g., `lmstudio`, `vllm`, `openai`, `gemini_compat`) verified against the eval suite before enabling a model.
- **Security:** **Indirect Prompt Injection Risk:** If an installed app name or macro name scraped from the TV/UPnP contains hostile text (unlikely on home TV, possible via DLNA media titles or malicious sideloaded app), injecting raw scraped strings into the system prompt could hijack tool calls. Mitigation: sanitize/whitelist all dynamic strings (alphanumeric + basic punctuation, max 40 chars) and delimit state cleanly as untrusted data.
- **Performance:** Cold model loading in LM Studio / Ollama (unloading after idle timeout!) causes a catastrophic **5–25 second** first-command stall when someone picks up the remote after dinner! Mitigation: configure the local inference server with **model pinning / keep-alive (`ttl = -1` / always loaded)** for the dedicated small TV model (uses only ~3–6 GB of the RTX PRO 5000's 48/72 GB or DGX Spark's 128 GB!).
- **Failure Modes:**
  - *LLM server offline / sleeping / LM Link disconnected:* Fast path MUST continue working 100% independently! Complex LLM commands fail gracefully within a strict **2.5 s timeout** (not 30 s hang) and display *"AI server unreachable — basic voice commands & D-pad still active"*.
  - *ASR homophones ("mute" vs "newt", "Hulu" vs "who knew", "volume 15" vs "volume 50"):* Fast path + LLM prompt include phonetic/alias hints (`"who knew"` -> confirm or fuzzy match only above strict threshold; safety clamp catches `15` -> `50`).
  - *Multi-step partial failure:* e.g., `power(on)` succeeds, `launch_app("youtube")` fails because TV is still booting (Tizen takes 4–8 s from cold off before accepting WS app launches!). Mitigation: Brain's `power(on)` step includes an explicit **ready-wait barrier** (polling `:8001/api/v2/` + WS handshake up to 10 s) before dispatching subsequent steps!
- **Support:** Every AI turn logs a structured trace (redacting transcript text if privacy-redaction mode is on): `route` (`fast_path` | `llm`), `provider`, `model`, `prompt_tokens`, `completion_tokens`, `ttft_ms`, `total_llm_ms`, `tool_calls`, `policy_overrides`, `tv_result`.
- **Rollout:** Gate every new local or cloud model behind the 120-case automated eval suite before promoting it to default.

---

## 7. Open Decisions

1. **Default Local Inference Host & Runtime:** RTX PRO 5000 Linux server vs. DGX Spark as primary, and **LM Studio (`llmster` + LM Link)** vs. **vLLM / `llama-server`** as serving runtime.
2. **Default Local Model Selection:** Exact candidate model to benchmark in the AI spike (e.g., 4B–8B dense instruct vs. small-active-param MoE quantized Q4/FP8/NVFP4 with thinking disabled).
3. **Cloud Failover Policy:** When local AI is unreachable, should the Brain **fail closed** (preserve 100% local privacy, fast-path only) or **fail open** to a configured cloud LLM? (Recommendation: **fail closed by default**, opt-in toggle for cloud fallback.)
4. **Conversational Multi-Turn Memory:** Stateless single-turn + tiny rolling window (last 3 turns within 60 s so *"turn it down a bit more"* works!) vs. longer session history. (Recommendation: 3-turn / 60-second ephemeral ring buffer — zero disk persistence, handles follow-ups like *"a bit quieter"*.)
5. **Volume Safety Thresholds:** Exact confirmation thresholds for `set_volume` jump delta (proposed: > +20 steps or > 60 absolute) and whether users can customize them.

---

## 8. Recommended Tests and Diagnostics (Including Feasibility Spike)

### AI Latency & Accuracy Spike (Target: 2–3 Hours on Owner's Actual GPU Hardware)
1. **Local Model Benchmark (RTX PRO 5000 & DGX Spark):** Serve 2–3 candidate models (e.g., 3B–4B, 7B–8B dense, and small-active-param MoE) via LM Studio (and LM Link from another machine). Measure with KV cache warm vs. cold and thinking disabled:
   - Prefill / TTFT (ms) on the ~750-token static tool schema
   - Total time for a 35-token JSON tool call (p50, p95 across 50 runs)
   - VRAM footprint while pinned continuously
   - JSON tool-call accuracy on a 30-prompt mini-eval subset
2. **Fast-Path vs. LLM Boundary Test:** Verify 50 fast-path commands match in < 5 ms with **0% false positives** on 30 multi-intent/complex prompts (which must escalate to LLM).
3. **Cold-Wake Multi-Step Chain Test (Simulated or Live TV):** Verify `"turn on the TV and open YouTube"` waits cleanly for TV network readiness after wake before issuing `ed.apps.launch`, and handles cancellation mid-wait.
