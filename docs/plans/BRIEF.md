# Planning brief: AI-native phone remote for smart TVs

You are one of two independent planners. Another agent is producing its own plan
for the same brief at the same time. Your plan will later be scored against it.

## Blind-work rules (mandatory)

- Write ONLY inside your own folder: `docs/plans/<your-folder>/` (given in your launch prompt).
- Do NOT read, list or open the other planner's folder (`docs/plans/fable/` or
  `docs/plans/neon/`, whichever is not yours), and do not read other Orca terminals or agents.
- Do NOT write code, install packages, or touch any hardware or network device.
  This is a planning task only. Desk research (official docs, protocol specs,
  open-source projects) is encouraged; cite sources.
- When you finish the v2 plan, stop and report the path of your v2 file. Do not implement.

## The problem

The owner is frustrated with smart-TV remote controls: the UI and latency of
navigating smart-TV software with a D-pad remote are awful. Goal: replace that with
something people already know intimately: their phone. Voice and the phone keyboard
should drive the TV: turn it on, navigate native menus and settings, remote functions
(volume, channels, input, playback), and installed apps (Netflix, Hulu, YouTube, etc.).

Product shape agreed so far (challenge it if you find strong evidence, but justify):

- **iPhone app (iOS first):** voice (speech-to-text) and keyboard input, quick controls,
  trackpad fallback.
- **AI layer:** natural-language request to tool calls (power, set/adjust volume, mute,
  switch input, launch app, list apps, type text, press keys, navigate menu, media
  control, get state). A deterministic fast path for common commands that skips the LLM.
  Must support both **cloud AI** and **local/self-hosted models** (the owner has a Linux
  server with an RTX PRO 5000 and an NVIDIA DGX Spark; "LM-link ready" means local models
  are reachable over the network, so design an OpenAI-compatible provider abstraction).
- **Hub / connector hardware:** plugs into the TV. Prototype on a **Raspberry Pi 4**
  (the owner has a Pi 5 but the design must work on a Pi 4). Long-term target: the
  simplest possible hardware (for example an ESP32-S3-class dongle), so the design should
  split a "brain" (AI and orchestration) from an "executor" (I/O to the TV).
- **TV control channels:** the TV maker's network interface first (direct actions), then
  HDMI-CEC (power-on, input), then USB HID keyboard/mouse emulation (fallback,
  typing), then IR (last resort).
- **First target TV: Samsung (Tizen).** Exact model and year are not known yet; treat
  them as an open decision and plan around year-to-year variation.
- **Out of scope for now:** monitors, building our own streaming box (DRM/app
  certification wall), Android app.

Known hard problems to address:

1. Reliable power-on from fully off (CEC vs Wake-on-LAN vs IR).
2. The AI cannot see the TV screen; native menu and settings navigation needs a
   strategy (for example recorded key paths per model, "teach once", state feedback).
3. Latency end to end (speech-to-text, LLM, TV command): target an interactive feel.
4. Samsung pairing, tokens, firmware drift, and what the Samsung interfaces can and cannot
   read or do (WebSocket remote API, REST app API, UPnP, SmartThings cloud).
5. Pi 4 specifics: USB gadget mode only on the USB-C port (power plus data splitter),
   CEC on micro-HDMI 0.
6. Phone-to-hub transport, discovery and security on the home network.
7. Whether the hardware truly earns its place versus an app-only approach.

## Method (follow it, adapted from a large-feature planning workflow)

This project is greenfield, with no code yet. Your "audit" is a domain and feasibility
audit, not a code audit.

1. **Focused audit passes.** Write one short artifact per domain in your folder, named
   `remote_tv_<domain>_audit_<YYYYMMDD_HHMMSS>.md`. Suggested domains:
   - `samsung_tv_control` (protocols, capabilities by model year, pairing, latency, limits)
   - `hub_hardware` (Pi 4 gadget mode, CEC, IR, power, path to ESP32-class hardware)
   - `ios_app_ux` (voice/keyboard UX, discovery, local-network permission, transport)
   - `ai_layer` (intent parsing, tool schema, fast path, cloud and local providers, latency, evals)
   - `security_privacy_ops` (pairing, auth on the LAN, secrets, voice privacy, updates, observability)

   Each artifact includes: scope; sources consulted; current state of the art and
   constraints; required design elements; first-degree consequences; second-degree
   consequences (compatibility, security, performance, failure modes, support, rollout);
   open decisions; recommended tests and diagnostics, including a hardware feasibility spike.
2. **Synthesis: v1 plan** `remote_tv_<YYYYMMDD_HHMMSS>_v1.md` with: summary and goals;
   non-goals; user-facing behavior; architecture and data flow; hub executor; hub brain/AI;
   iOS app; protocols and interfaces (hub API, tool schema); security and privacy;
   deployment and configuration; compatibility and rollout; observability and
   diagnostics; test and evaluation plan (including an AI command eval set and a latency
   budget); risks; open decisions; phase breakdown with exit criteria; definition of done.
3. **Second audit gate.** Critically audit your own v1 against your audit artifacts:
   missing integration points, risks, failure modes, test paths, unrealistic assumptions.
   Write `remote_tv_v1_second_audit_<YYYYMMDD_HHMMSS>.md`.
4. **v2 plan** `remote_tv_<YYYYMMDD_HHMMSS>_v2.md` that resolves the second-audit findings.
   Include a short changelog from v1. This is your final deliverable.

Preserve open decisions explicitly instead of silently choosing anything that affects
hardware, security, UX or cost. Be concrete: named protocols, ports, libraries, and
measurable exit criteria. Mark anything you could not verify as unverified.
