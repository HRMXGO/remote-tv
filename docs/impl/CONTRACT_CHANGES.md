
## From lane `tv` (no change to interfaces.py; notes for `brain`)

- `SamsungTVDriver` implements `TVDriver` exactly. Extra methods the router may use (all async,
  all return `StepResult` unless noted): `set_mute(on: bool | None)` (None = toggle; UPnP setter
  with readback, falls back to `KEY_MUTE` reported `detail="toggled"`), `get_mute() -> bool|None`,
  `adjust_volume(delta)`, `send_keys(keys, repeat=1)`, `move_pointer(dx, dy)`, `end_text()`,
  `close_app(app_id)`, `app_status(app_id) -> dict|None`, `wait_until_on(timeout_s) -> TVState`,
  `wait_ws(timeout_s) -> bool`, `device_info() -> dict`, `pair() -> str`, `prewarm() -> str`.
  Properties: `connection_state` / `conn_state` (str), `ime_open` (bool), `paired` (bool).
  `add_listener(cb(event, data))` delivers `conn_state` changes (incl. `awaiting_allow` = show
  "press Allow on the TV"), `cert_changed`, and TV events (`ms.remote.imeStart`/`imeEnd`).
- Convention matches router.py: `FAILED` means not delivered; every result also carries
  `data["delivered"]` (bool). `StepResult.tool` holds a driver-level name (`send_key`,
  `type_text`, `end_text`, `pointer`, ...): the router should overwrite it with the real ToolCall.
- **Pairing vs prewarm.** `connect()` pairs when there is no token, and the TV's Allow prompt can
  take up to 30 s. Wrapping it in `wait_for(..., 5)` (as `Coordinator.prewarm` does now) cancels
  the socket and dismisses the prompt. Suggest: `prewarm` -> `driver.prewarm()` (reconnects only
  with a stored token, never raises a prompt); explicit pairing -> `driver.pair()` with a >= 35 s
  timeout, reporting progress from the `conn_state` listener. Commands never raise a prompt: with
  no token they return `FAILED` with `detail` "not connected (idle)".
- Build with `remotetv.tv.make_driver(cfg.tv)`; unknown brain keys in `[tv]` (`driver`,
  `text_method`) are ignored. Tokens persist to `[tv].token_file` (default
  `~/.remotetv/tv_tokens.json`, mode 0600).

## ai lane (no change to interfaces.py; conventions the brain should know)

- `Planner.plan()` may **raise** `remotetv.ai.PlanningError` (a `RuntimeError`) with `.status`
  `failed` (message "I couldn't turn that into a safe action") or `cancelled`. Map it to
  `nl.result` with that status and `str(e)` as the text. Suggest the Protocol docstring say so.
- Confirmation from the AI risk policy is returned as one `ask_user` call with options
  `["Confirm", "Cancel"]` plus an extra arg `confirmation: {id, reasons, calls}`. When the
  chosen option comes back as a new request (HUB_API.md `nl.ask`), `plan("Confirm")`
  returns the stored calls without a model call; `plan("Cancel")` raises `PlanningError(cancelled)`.
  Brain may instead show it as `nl.confirm` and call `planner.confirm(id)`.
- Normalized args: `launch_app.app`/`search_app.app` are catalog **app_ids**;
  `switch_input.source` is canonical (`HDMI1`..`HDMI4`, `TV`); `press_keys.keys` are Samsung
  `KEY_*` names (all accepted by `core.keys.normalize_key`); `press_keys.repeat` is never null.
- `media_control.action` limited to the brain's set (play, pause, play_pause, stop, rewind, fast_forward).
- Construction: `remotetv.ai.build_planner(cfg.ai)`; ignores unknown top-level keys such as `planner`.
  Optional: `planner.remember(text, calls)` after Tier 1 turns so Tier 2 follow-ups see them.

## From lane `brain` (no change to interfaces.py; how the brain consumes the other lanes)

- **Construction.** `core/adapters.py` builds components from config: `[tv] driver = "auto"` ->
  `remotetv.tv.make_driver(cfg.tv)`; `[ai] planner = "auto"` -> `remotetv.ai.build_planner(cfg.ai)`;
  `[executor] client = "auto"` -> `remotetv.execclient.make_executor_client(cfg.executor["socket"])`.
  Any of them can be named explicitly as `"module:factory"`. If the TV driver is missing the hub
  falls back to the in-memory `core.fakes.FakeTV` and says so in `caps.components`.
- **Samsung token file** defaults to `<data_dir>/secrets/tv_tokens.json` (brain sets
  `cfg.tv["token_file"]` before calling `make_driver`), not `~/.remotetv/`.
- **Delivery semantics used by the router (4.6).** TV driver: `FAILED` = provably not delivered
  unless `data["ambiguous"]` or `data["delivered"] is True`. Executor: `delivery ==
  "not_delivered"` (falls back to the 8.4 provable-code list when `delivery` is absent). Only
  provable non-delivery lets a relative action move to the next channel.
- **Prewarm / readiness** call `driver.prewarm()` when present (never raises an Allow prompt).
  Explicit pairing is `driver.connect()` at hub start with a 35 s budget.
- **AI lane.** `PlanningError` -> `nl.result` with `e.status` and `str(e)` as the text. An
  `ask_user` carrying `confirmation` is shown as **`nl.confirm`**; yes -> `planner.confirm(id)`
  and the returned calls run without a second brain-side confirmation; no/timeout ->
  `planner.cancel(id)`. A plain `ask_user` is shown as `nl.ask` and the answer is re-planned as
  `"<original text> — <answer>"`. `planner.remember(text, calls)` is called after Tier 1 turns.
- **CEC from the brain** always goes `cec.claim` (once) then `cec.tx` to logical address 0.
