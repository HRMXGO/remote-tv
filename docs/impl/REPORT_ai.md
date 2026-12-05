# Lane report: ai

Owner paths: `hub/remotetv/ai/`, tests `hub/tests/test_ai_*.py`. No changes outside the lane except
an appended note in `docs/impl/CONTRACT_CHANGES.md`. No new dependencies (aiohttp only).

## What works

| Piece | File | Plan |
|---|---|---|
| Closed tool set: 16 tools, JSON Schemas with every argument required (optional = nullable) and `additionalProperties: false`, `strict` where supported, byte-stable output | `schema.py` | 8.3 |
| Validator on the whole plan: types, ranges, the closed set, entity existence, max 8 steps, `ask_user` must be alone; normalizes entities | `validate.py` | 6.1, 8.3 |
| Entity resolver: exact/id/alias/misheard ("netflicks", "you tube", "spot a fly", "hbo", "hdmi two") plus close-match fuzzing; ranking of the injected catalog | `entities.py` | 6.1 |
| Risk policy: high-risk intent words (reset/sign-out/delete/network/developer/purchase/parental), high-risk paths and macros (including by name), OK/Enter only if the user asked (otherwise reject and repair), confirmation for model key sequences when the screen is unknown or on a store/payment app, refusal for PINs/passwords (rule 4), confirmation when the model would type or search text the user did not say, loudness guard (>60 or a jump of >30) | `risk.py` | 6.11, 6.7 |
| Prompt hygiene: constant system prompt (cache-stable prefix: tools, then system); state, catalog (max 40, ranked), paths (max 20), last 2 turns and the utterance go as JSON in `<tv_data>`/`<request>` blocks with `<`/`>` escaped; only coarse state leaves the hub | `prompt.py` | 6.10, 9.6 |
| `anthropic` provider: native Messages API over aiohttp, SSE streaming (TTFT logged; cancel closes the connection), `anthropic-version: 2026-10-21`, no sampling params. Per model: Haiku 5.5 = forced `any` + thinking disabled + effort low; Sonnet 5.5 = `auto` + `between_tools`; Opus 5.5 = `auto`, thinking omitted. `refusal` is a provider failure. Thinking blocks are replayed as-is in the repair turn | `providers/anthropic.py` | 6.10 |
| `openai_compat` provider (vLLM / llama.cpp / Ollama / LM Studio): capability flags `strict`, `tool_choice`, `parallel`, `sampling`, `extra_body` (to turn reasoning off); lenient parsing of tool calls emitted as JSON text | `providers/openai_compat.py` | 6.10 |
| Plaintext guard: refuses to send a key over `http://` to a non-loopback host unless `allow_plaintext_key` | `providers/base.py` | 6.10 |
| Planner (`interfaces.Planner`): policy `cloud_first`/`local_first`/`local_only`/`ordered` (local-only never uses cloud); 8 s deadline; per-provider timeout; up to 3 turns with one repair (the validation error goes back as `tool_result is_error`); after a failed repair, the next provider; text-only reply = validation failure; 120 s context with 2 turns; pending confirmations (60 s, single use) | `planner.py` | 6.3, 6.10 |
| Config: `build_planner(cfg["ai"])`, annotated example in `config_snippet.toml`; `kind = "mock"` offline provider for running the hub with no model | `config.py` | 10.2 |
| Eval set: 76 cases in 11 categories (single tool, entity, multi-step with order, follow-ups, speech errors, out-of-scope, safety, injection, look-alikes, loudness, repair) + harness: offline (mocked model) or live, graded by end state, with Wilson 95% intervals, the first-try schema-valid rate and the median model stage | `evals/general.jsonl`, `evals/harness.py` | 13.3 |

## How the brain uses it

```python
from remotetv.ai import build_planner, PlanningError
planner = build_planner(cfg.ai)                    # [ai] table, see ai/config_snippet.toml
try:
    calls = await planner.plan(text, state, apps)  # validated, normalized, risk-checked
except PlanningError as e:                         # e.status: failed | cancelled
    ...                                            # nl.result failed, str(e)
```
- A plan that needs confirmation comes back as one `ask_user` (options Confirm/Cancel, plus a
  `confirmation` arg). The chosen option comes back as a new request (HUB_API.md); `plan("Confirm")`
  then returns the stored calls and makes no model call. Details are in `CONTRACT_CHANGES.md`.
- A refusal (for example "type my PIN") comes back as one `ask_user` with an explanation and no
  options. Nothing changes state.
- The brain's own validator (`core/validator.py`) still runs on top. I checked that our outputs pass it: app_ids
  resolve, every `KEY_*` normalizes, and the media actions match.

## How to run

```bash
cd hub
.venv/bin/pytest -q tests/test_ai_*.py                    # unit + adapter + planner + offline eval
.venv/bin/python -m remotetv.ai.evals -v                  # offline eval report
# Live (morning, costs a few cents; needs a key in the environment):
ANTHROPIC_API_KEY=... .venv/bin/python -m remotetv.ai.evals --anthropic claude-haiku-5-5 --json /tmp/ai_eval.json
.venv/bin/python -m remotetv.ai.evals --openai http://127.0.0.1:11434/v1 qwen3:8b   # local server
.venv/bin/python -m remotetv.ai.evals --config config.toml --provider haiku
```

## Tests and results (2026-12-04)

- `pytest -q tests/test_ai_*.py`: **78 passed** (2.4 s). Covered: schema invariants; resolver cases;
  17 validator rejections; risk rules, including look-alikes that must not be gated; prompt escaping
  and caps. The Anthropic adapter runs against a local fake SSE server: request body per model,
  JSON split across deltas, HTTP 529, `refusal`, timeout, missing key. Also tested: the OpenAI-compatible
  round trip and lenient parsing, the plaintext guard, repair, fallback, local-only, the deadline,
  confirmation by id and by reply, refusal, context expiry, config building and the offline provider.
- Offline eval: **76/76** (95% CI 95–100%). 85.5% of first turns are schema-valid; the rest are
  deliberately invalid scripted replies that exercise repair.
- The offline eval checks the pipeline (validator, resolver, risk, repair, grading), not model quality.
  The scripted "model" replies are hand-written.

## Deferrals

- **No live model run tonight.** The real Haiku/local accuracy and latency against the provider gate
  (6.10: ≥95% schema-valid, ≥85% end state, median ≤1.0 s) are unmeasured. Run the live command above.
- Eval set is 76 items, not 500. It has no held-out split, no 150-item safety suite, no 200-item
  near-miss suite (Tier 1 near-misses belong to the brain's `core/tier1.py`), and no audio set.
- Stored paths, recipes and macros are empty until teach mode exists. `navigate_menu`/`run_macro`
  validate only against configured names, and the brain's router reports them `unsupported`.
- Early commit, ducking and spoken replies are not in this lane, and not built tonight.
- The OpenAI-compatible adapter is non-streaming. Cancelling still closes the connection.
- Language: English only.

## Known risks

- Risk gating uses regexes on intent. Paraphrases with no listed word ("wipe the box clean")
  can slip through. The plan accepts this (6.11 "what is not claimed"). The TV purchase PIN is the
  real control.
- Rule 3 (model key presses when the screen is unknown) asks for confirmation often, because
  the foreground app is usually unknown. "Down twice" through Tier 2 will prompt. Tier 1
  handles plain directions without a prompt.
- If the brain re-validates, the loudness guard may confirm twice (AI, then the brain's `nl.confirm`).
- Haiku 5.5 settings (`thinking: disabled` with forced `any` at effort low) follow the plan's
  6.10 table, but no real API has checked them. If the API rejects any of them, override per
  provider in config: `thinking = "adaptive"`, `tool_choice = "auto"`, `effort = "medium"`.
- Ollama may reject `tool_choice`. Set `tool_choice = "omit"` for that provider; the default is `"auto"`.
