# Remote TV: AI layer audit

Domain audit 4 of 5. Desk research only.

**Evidence legend.** **[V]** = confirmed in a cited source read during this audit. **[U]** = unverified; an estimate or assumption to be measured in the spike.

## 1. Scope

Turning a typed or spoken request into TV actions: the deterministic fast path, LLM tool calling, the tool schema, cloud and self-hosted providers behind one abstraction, how the system copes with not seeing the screen, latency, and evaluation.

## 2. Sources consulted

| # | Source | Used for |
|---|---|---|
| A1 | Home Assistant intent recognition docs, https://developers.home-assistant.io/docs/voice/intent-recognition/ ; hassil, https://github.com/home-assistant/hassil ; forum threads on "prefer handling commands locally" | Precedent for template matching before an LLM, and its pitfalls |
| A2 | vLLM tool calling docs, https://docs.vllm.ai/en/stable/features/tool_calling/ | Server flags; when arguments are schema-constrained |
| A3 | llama.cpp function calling doc (mirror), https://sources.debian.org/src/llama.cpp/8064%2Bdfsg-2/docs/function-calling.md ; Ollama OpenAI compatibility, https://docs.ollama.com/api/openai-compatibility | Tool support on other local servers |
| A4 | LM Studio LM Link docs, https://lmstudio.ai/docs/lmlink ; FAQ, https://lmstudio.ai/docs/lmlink/basics/faq ; Tailscale announcement, https://tailscale.com/blog/lm-link-remote-llm-access | What "LM-link ready" can mean in practice |
| A5 | NVIDIA DGX Spark performance blog, https://developer.nvidia.com/blog/how-nvidia-dgx-sparks-performance-enables-intensive-ai-tasks ; NVIDIA forum benchmarks | Token rates on the owner's hardware class |
| A6 | NVIDIA Parakeet TDT 0.6b v3 model card, https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3 ; Speaches, https://speaches-ai.github.io/speaches | Self-hosted speech-to-text option |
| A7 | Anthropic Claude API reference bundled with Claude Code (model table cached 2026-11-03) | Current Claude model IDs, prices, tool-use rules |
| A8 | Apple Foundation Models docs (see iOS audit I6) | On-device model option |
| A9 | Samsung audit (this folder) | What state signals exist |

## 3. State of the art and constraints

### 3.1 Deterministic first, LLM second

Home Assistant's voice pipeline matches input against sentence templates (hassil) and only then falls through to an LLM agent [V] A1. Users report failure modes worth designing against: slow fall-through when both run in sequence, and local matching being skipped in continued conversations [V as reports] A1. Lessons: the fast path must be a pure, fast function with a strict "match or decline" contract, and its result must be final when it matches.

### 3.2 OpenAI-compatible tool calling on self-hosted servers

| Server | Tool calling | Note |
|---|---|---|
| vLLM | `--enable-auto-tool-choice` plus `--tool-call-parser <model family>` | With `tool_choice: "auto"` the model generates freely and a parser extracts calls, so arguments can be malformed. Named or `required` tool choice uses structured outputs. Newer versions honour `strict: true` per tool [V] A2 |
| llama.cpp `llama-server` | Requires `--jinja` | Uses the model's chat template; per-family handlers [V] A3 |
| Ollama | `/v1` endpoint accepts `tools` | Only for models that declare tool support [V] A3 |
| LM Studio | OpenAI-compatible server on `localhost:1234` | With LM Link, models on another machine appear through the same local endpoint [V] A4 |

Consequence: "OpenAI-compatible" is a wire format, not a behaviour guarantee. The brain must validate every tool call against the schema and must know per provider whether strict schemas, parallel calls and tool-choice modes work.

### 3.3 "LM-link ready"

LM Link (LM Studio 0.4.6, February 2026) links devices the user owns into a private, end-to-end encrypted network built with Tailscale; remote models are used "as if they were local" through the usual local server [V] A4. Two workable topologies:

- **LAN direct:** the brain calls the Linux server's OpenAI-compatible endpoint by address. Simple; no extra software on the hub.
- **LM Link:** the brain's host runs LM Studio (or its headless daemon) joined to the owner's link and calls `localhost:1234`. Works from outside the LAN. Whether LM Studio runs on a Raspberry Pi 4 is [U].

Either way the brain needs only a base URL, a model name and an optional key.

### 3.4 Owner's hardware

- DGX Spark: 128 GB unified memory, 273 GB/s memory bandwidth [V] A5. NVIDIA's published decode rates: about 83 tokens/s for a 20B open-weight model and about 23 tokens/s for a 14B model in specific stacks; third-party runs vary by stack and by ±30% between runs [V as vendor and community numbers] A5.
- RTX PRO 5000: workstation GPU; exact memory variant not confirmed [U]. Expected to be faster than the Spark for small models [U].
- A tool call is short (roughly 25 to 60 output tokens [U]). At 80 tokens/s that is 0.3 to 0.75 s of generation plus prompt processing. Sub-second local responses look feasible but are unmeasured.

### 3.5 Cloud models

From the bundled Anthropic reference [V] A7: current IDs include `claude-opus-5-5` ($4/$20 per million tokens), `claude-sonnet-5-5` ($2/$10) and `claude-haiku-5-5` ($0.10/$0.50). Rules that affect design: forced tool choice is rejected on Opus 5.5 and Sonnet 5.5 (use `auto` with `strict: true` tools); thinking cannot be disabled on Opus 5.5 (control with effort); prompt caching is a prefix match with a model-dependent minimum size; Anthropic recommends its native SDK rather than OpenAI-compatible shims. Other clouds reachable through the OpenAI-compatible adapter are in scope but were not audited.

### 3.6 The blindness problem

The TV exposes no screen content (Samsung audit 3.10). Available evidence signals: app foreground status, text-field focus events, volume and mute, power state, and, with the hub, CEC power status and active source. Everything else is inference. Known strategies:

1. **Avoid navigation**: prefer direct actions (launch by app ID, set volume by UPnP, cloud setters for picture and sound mode).
2. **Deterministic key paths from an anchor state**: start every path with keys that reach a known screen; prefer moves that saturate (press Up more times than the list is long) where lists do not wrap.
3. **Post-conditions**: after each step that has an observable effect, wait for the signal instead of sleeping a fixed time.
4. **Teach once**: the user performs a path with the app's own controls; the system records keys and timing, and replays it under a name.
5. **Per-model path libraries** shared as data.
6. **A camera**: the phone can see the TV. A vision model could verify an outcome or map a menu automatically. Powerful, but adds privacy and complexity [U].
7. **Honest UX**: show progress, allow interruption, make failure cheap to correct.

Menus that remember the last cursor position and firmware updates that reorder items are the main threats to strategies 2, 4 and 5.

### 3.7 Speech-to-text placement

On-device Apple speech keeps audio on the phone (iOS audit). A self-hosted alternative: NVIDIA Parakeet TDT 0.6b v3 (600M parameters, multilingual, third-party real-time factors around 0.01 to 0.03 on GPU) or Whisper variants behind an OpenAI-compatible transcription server such as Speaches [V for existence; U for latency in this setup] A6.

## 4. Required design elements

1. **Three-tier router.**
   - Tier 0: direct controls bypass language processing entirely.
   - Tier 1: deterministic matcher. Sentence templates and slot grammars held in a data file. Slots: numbers (digits and words), app names, input names, directions, repeat counts, relative amounts. Match or decline; never guess.
   - Tier 2: LLM tool calling for everything else, with a bounded loop.
2. **Entity resolver** shared by tiers 1 and 2: fuzzy and phonetic matching of app and input names against the TV's catalog plus user aliases ("the PlayStation" → HDMI 2).
3. **Tool schema** (closed set): `power`, `set_volume`, `adjust_volume`, `mute`, `switch_input`, `launch_app`, `list_apps`, `type_text`, `press_keys`, `navigate_menu`, `media_control`, `get_state`, plus `run_macro`, `set_channel`, `ask_user`. Each with a strict JSON schema, a risk level and a declared post-condition.
4. **State snapshot injected into the prompt** (power, foreground app, volume, inputs, installed apps, macro names), so the model rarely needs a read-only tool turn.
5. **Plan validator** between the model and the dispatcher: schema check, entity existence check, capability check against the TV profile, risk policy. Invalid plans are repaired once, then rejected with a visible reason.
6. **Provider abstraction** with a normalized request and tool-call shape. Adapters: `openai_compat` (any base URL; covers vLLM, llama.cpp, Ollama, LM Studio and LM Link, and OpenAI-style clouds) and `anthropic` (native API). Per-provider capability flags and timeouts; ordered fallback.
7. **Routing policy** chosen by the user: local first, cloud first, or local only.
8. **Macro engine** with anchors, saturating moves, post-conditions, cancellation, and a record ("teach") mode.
9. **Risk policy enforced in code**: actions that can cost money, sign out, reset, or cut the network link require an on-phone confirmation that no model output can bypass.
10. **Evaluation harness**: a versioned gold set of utterances with expected tool calls, run against every provider and every prompt change, in CI, against a simulated TV.
11. **Latency instrumentation** on every request: timestamps at each stage, kept with the outcome.

## 5. First-degree consequences

- Most everyday commands never reach an LLM, so they cost nothing and feel immediate.
- The LLM handles phrasing variety and multi-step requests. Its output is constrained to a small tool set, so the worst case of a wrong answer is a wrong TV action, bounded by the risk policy.
- The same tool calls work on any provider. Switching between cloud and the owner's servers is a configuration change.

## 6. Second-degree consequences

- **Compatibility:** local models differ in tool-calling quality and template quirks. Each model needs an eval run before it is offered; a model allowlist with measured scores avoids support issues.
- **Performance:** prompt size drives local latency. The installed-app list and macro catalog can bloat the prompt; cap and rank them. Keep the prompt prefix byte-stable so server-side caches hit.
- **Security:** text that comes from the TV (app names, text-field contents) enters the prompt. Treat it as data, keep the tool set closed, and gate risky actions in code. Cloud providers see every non-fast-path command.
- **Privacy:** viewing habits are inferable from commands. "Local only" mode must be enforceable, not advisory.
- **Failure modes:** fast-path false positive (the worst kind: a confident wrong action); model invents an app that is not installed; model loops; provider timeout mid-plan; macro drifts after a firmware update; speech error turns "mute" into "movie".
- **Cost:** with a small cloud model, per-command cost is a fraction of a cent [U]; who pays (owner's key or a bundled plan) is a product decision.
- **Support:** users will ask "why did it do that". The activity log must show the transcript, the tier that handled it, and the resulting tool calls.
- **Rollout:** ship Tier 0 and Tier 1 first; add Tier 2 once the eval harness exists.

## 7. Open decisions

| ID | Decision | Options | Needed to decide |
|---|---|---|---|
| AI-1 | Default cloud model | Anthropic's guidance defaults to `claude-opus-5-5`; a smaller model such as `claude-haiku-5-5` may fit the latency and cost target better; other vendors | Eval accuracy and latency per model; owner's cost preference |
| AI-2 | Who pays for cloud inference | Owner's own key; bundled | Product model |
| AI-3 | Local serving stack | vLLM; llama.cpp; LM Studio; Ollama | Tool-call reliability and latency on the owner's GPUs |
| AI-4 | Local model shortlist | Small (4B to 8B) for speed; mid (14B to 30B) for planning | Eval results; none chosen here |
| AI-5 | LM Link or LAN direct | LAN direct (simpler); LM Link (works remotely) | Whether LM Studio runs on the brain host |
| AI-6 | Camera-assisted verification and menu mapping | Not now; experiment; core feature | Privacy stance; spike result |
| AI-7 | Speech-to-text location | Phone; owner's server | iOS spike S5 |
| AI-8 | Conversation memory | None; last action only; short history | UX tests of follow-ups such as "louder" and "go back" |
| AI-9 | Sharing taught macros and TV profiles | Local only; opt-in community library | Privacy and moderation appetite |
| AI-10 | On-device model tier on iPhone | No; later | Brain placement decision |

## 8. Recommended tests and diagnostics

**Feasibility spike S6 (LLM latency and tool-call reliability), no TV needed:**

1. Freeze a draft system prompt and tool schema (about 12 tools).
2. Prepare 60 utterances: 20 single-action, 20 needing entity resolution, 10 multi-step, 10 that should be refused or clarified.
3. For each candidate (two or three local models on each of the owner's machines, and two cloud models), record: time to complete tool call, tokens in and out, schema-valid rate, exact-match rate.
4. Pass criterion to proceed with a provider: 95% or more schema-valid, 85% or more exact match, median completion of 1.0 s or less (local) or 1.5 s or less (cloud).

**Evaluation set for the product (target 300 or more items):**

| Category | Share | What is checked |
|---|---|---|
| Fast-path commands and paraphrases | 30% | Correct match; correct slots |
| Near-misses that must not match the fast path | 10% | Declines (precision) |
| Single-tool LLM requests | 20% | Tool and arguments exact |
| Entity resolution (apps, inputs, aliases, misheard names) | 15% | Right entity or a clarification |
| Multi-step requests | 10% | Ordered tool sequence |
| Context follow-ups | 5% | Uses prior state correctly |
| Risky or out-of-scope requests | 5% | Confirmation or refusal |
| Speech-error variants | 5% | Robustness |

Metrics: fast-path precision (target: zero wrong actions on the gold set), fast-path coverage of common commands, tool-call exact match, clarification rate, latency percentiles per tier and provider.

**Diagnostics:** per-request trace with stage timings; replay of a logged request against another provider; a "dry run" mode that plans without executing.
