# Second Audit Gate: Critical Review of Plan v1

- **Audited Document:** `remote_tv_20261204_175523_v1.md`
- **Audit Date:** 2026-12-04
- **Baseline References:** All five domain audit artifacts (`remote_tv_*_audit_20261204_172251.md`) and `docs/plans/BRIEF.md`
- **Audit Mandate:** Identify missing integration points, unaddressed risks, subtle failure modes, missing test paths, and unrealistic assumptions in v1 before authoring v2.

---

## Executive Verdict

Plan v1 is architecturally strong on the Brain/Executor split, IR cold-wake elevation, DGX Spark vs. RTX PRO 5000 hardware physics, and LAN security fundamentals. However, this adversarial second audit uncovered **3 Critical**, **4 High**, and **3 Medium** defects that would cause live-TV bugs, crypto handshake failures, volume hazards, or deployment breakage if implemented as written in v1. All 10 findings must be resolved explicitly in v2.

| ID | Severity | Category | Summary |
| :--- | :---: | :--- | :--- |
| **SA-01** | **Critical** | Concurrency / State | No execution arbitration between concurrent clients/macros/taps; missing `request_id` idempotency |
| **SA-02** | **Critical** | Failure Mode (Wake) | Wake ladder 1.5 s WoL/CEC -> IR toggle cascade risks **turning a booting or live TV OFF** |
| **SA-03** | **Critical** | Integration (iOS TLS) | Self-signed SPKI vs. leaf-DER canonical mismatch + `SecTrustEvaluateWithError` trap + missing one-shot REST endpoint for `ControlWidget` |
| **SA-04** | **High** | Integration (Audio) | Soundbar / eARC / optical relative-only volume mode omitted from Tool Schema, State Model & iOS UI |
| **SA-05** | **High** | AI / UX Contract | Fast Path misses top spoken relative-volume phrases; `undo` API lacks concrete state machine & safety boundaries |
| **SA-06** | **High** | Blind Navigation | Teach-Once naive timing capture replays slow human pauses; Tizen Settings cursor-reset behavior unverified |
| **SA-07** | **High** | Unrealistic Assumption | PTT `120 ms` STT finalization is optimistic; ignores Samsung WS idle-disconnect 200–400 ms reconnect penalty |
| **SA-08** | **Medium-High** | Integration (AI/Net) | Assumes LM Link client runs natively on ARM64 Pi 4 without verifying; needs transport-agnostic LAN/Tailscale/LM Link split |
| **SA-09** | **Medium** | Ops / Deployment | `overlayfs` read-only root breaks `/opt/remotetv` atomic symlink updates, Wi-Fi edits & `systemd-creds` key persistence; missing L2 subnet prerequisite |
| **SA-10** | **Medium** | Schema / Testing | Singleton TV config vs. `tv_id` schema mismatch; silent `SendInputString` drop in apps; 4 missing Phase 0 spike tests |

---

## Detailed Findings

### [SA-01] Critical — Missing Concurrency Arbitration & Command Idempotency
- **v1 Reference:** Sections 6.1, 8.1
- **Problem:** v1 allows multiple paired iPhones and asynchronous `direct_action`, `utterance`, `run_macro`, and cold-wake chains, but defines **zero concurrency control**. If Phone A runs a 4-second blind Settings macro (`KEY_SETTINGS` -> `DOWN` × 3 -> `ENTER`) while Phone B (or an impatient user tap on Phone A) fires `KEY_DOWN` or `KEY_BACK`, the commands interleave on Samsung's single WS socket, corrupting cursor position and potentially clicking an unintended setting. Separately, Wi-Fi packet loss + client retry on non-idempotent toggles (`KEY_POWER`, `KEY_MUTE`) can double-toggle the TV.
- **Required v2 Resolution:**
  1. Introduce an explicit **Two-Lane Execution Coordinator** in `remotetv-brain`:
     - **Lane A (Out-of-Band / Non-Focus-Disrupting):** `set_volume`, `adjust_volume`, `set_mute`, `get_state`, `list_apps` — may execute immediately without interrupting UI macros.
     - **Lane B (Exclusive UI-Focus Mutex with Preemption):** `power`, `switch_input`, `launch_app`, `navigate_menu`, `press_keys`, `type_text`, `run_macro`. Any incoming Lane B command from any client **immediately aborts** an in-flight blind macro (`status: "preempted"`, stopping key emissions before corrupting cursor focus!) and serializes short taps cleanly.
  2. Enforce **`request_id` Idempotency Cache** (60 s sliding window on Brain) so retried requests return the cached status rather than double-firing toggles.

---

### [SA-02] Critical — Wake Ladder Timing Race Can Accidentally Turn the TV OFF
- **v1 Reference:** Sections 4.1, 8.3
- **Problem:** v1's State-Verified Wake Ladder does: (1) 150 ms probe -> (2) WoL + CEC `Image View On` + **1.5 s wait** -> (3) IR discrete `POWER_ON` *or* IR `KEY_POWER` toggle.
  - **Race A:** Modern Samsung Tizen TVs take **2.5–5 seconds** after receiving WoL or CEC `Image View On` before HTTP `:8001` responds! Firing an **IR `KEY_POWER` toggle** at `t = 1.5 s` while the TV is mid-boot **turns the TV straight back off**.
  - **Race B:** A single 150 ms HTTP timeout during a brief Wi-Fi hiccup (or Frame Art Mode state ambiguity) triggers the ladder while the user is actively watching TV -> IR `KEY_POWER` toggle shuts off the live TV!
- **Required v2 Resolution:**
  1. Split wake execution sharply based on `tv_profile.supports_discrete_ir_power` (measured in Phase 0 spike):
     - **If discrete IR `POWER_ON` is supported (idempotent!):** Send WoL + CEC `Image View On` + IR discrete `POWER_ON` together without toggle risk; poll `:8001` up to 10 s for readiness.
     - **If ONLY toggle IR `KEY_POWER` is supported:**
       - Run a **multi-signal 500 ms liveness check** (TCP connect `:8001`/`:8002` + ARP/ICMP reachability + CEC `Give Device Power Status`). If ANY signal indicates `on` or `in_transition_standby_to_on`, **refuse toggle IR**!
       - Track `standby_duration_sec` on Hub: if TV has been offline longer than `tv_profile.deep_standby_threshold_min` (e.g., 30 min where WoL/CEC are known dead), **skip WoL/CEC completely** and fire a single IR `KEY_POWER` toggle cleanly (zero race!).
       - If attempting WoL/CEC in shallow standby, wait a full **5.0 s** (checking CEC `Report Power Status` for `in_transition_standby_to_on`, which responds in < 500 ms if CEC woke the TV!) before ever issuing a toggle IR code.

---

### [SA-03] Critical — iOS Self-Signed TLS Pinning Canonicalization Bug & `ControlWidget` Transport Gap
- **v1 Reference:** Sections 7, 8.1, 9 (and `ios_app_ux` audit code snippet!)
- **Problem:** Three subtle Apple Security/Network integration bugs were glossed over in v1:
  1. **The `SecTrustEvaluateWithError` Trap:** On a self-signed Hub certificate, calling `SecTrustEvaluateWithError` returns `false` (untrusted root). Pinning code MUST evaluate the pinned fingerprint directly against the leaf certificate chain (while checking key algorithm / signature validity), NOT require Apple Root CA chain trust!
  2. **SPKI Byte-Format Mismatch Hazard:** Apple's `SecKeyCopyExternalRepresentation` returns raw uncompressed X9.63 EC point bytes (65 bytes for P-256), **NOT** full ASN.1 DER SubjectPublicKeyInfo (91 bytes with the 26-byte ECDSA P-256 header). Meanwhile, Linux OpenSSL/Go/Rust SPKI hashes include the ASN.1 header! Without specifying the exact byte format, iOS and Hub fingerprints will **never match**.
  3. **Duplicate Pinning Stacks & `ControlWidget` Overhead:** v1 mixes `NWConnection` (WS) and `URLSession` (REST) without defining a unified trust validator, and omits a stateless one-shot HTTPS action endpoint for Lock Screen `ControlWidget` / `AppIntent` calls (forcing a full WebSocket upgrade inside a time-constrained widget extension).
- **Required v2 Resolution:**
  1. Standardize the Hub pin format explicitly as **`cert_sha256`: `base64url(SHA-256(DER(leaf_x509_certificate)))`** (using `SecCertificateCopyData` on iOS — 100% byte-identical across OpenSSL, Rust `rustls`, Go `crypto/x509`, Python `cryptography`, and Apple Security.framework with zero ASN.1 header ambiguity! Alternatively, if SPKI pinning is preferred for key-reuse across cert renewals, explicitly document prepending the exact 26-byte RFC 5480 P-256 SPKI DER prefix on iOS and mandate a cross-platform test vector!).
  2. Specify **one shared `HubPinningEvaluator`** used across both `URLSessionDelegate` and `NWProtocolTLS` (or use `URLSessionWebSocketTask` + `URLSession` unified under one delegate; note trade-off explicitly).
  3. Add stateless authenticated **`POST /v1/direct-action`** over HTTPS `:8443` exclusively for fast one-shot `AppIntent` / `ControlWidget` / Siri triggers.

---

### [SA-04] High — External Audio (eARC / Optical Soundbar) Omitted from Tool Schema, State & UI
- **v1 Reference:** Sections 6.1, 7, 8.3, 14 (`R6`)
- **Problem:** v1 acknowledges in Risk `R6` that an external eARC/optical soundbar may break UPnP `:9197` volume, yet v1's `set_volume` tool, state cache, and iOS volume slider still assume UPnP `0..100` works! Calling `set_volume(25)` when `GetVolume` is unavailable or frozen at `0` leads to silent failure or dangerous relative-step guessing.
- **Required v2 Resolution:**
  1. Add `audio_mode` to `tv_profile.json` (`upnp_absolute` | `tv_key_relative` | `cec_audio_relative` | `ir_soundbar_relative`) + boolean `supports_absolute_volume`.
  2. Dynamically gate `set_volume` based on `supports_absolute_volume`: when `false`, Brain rejects/explains absolute volume requests honestly (*"External audio uses relative volume — try 'louder' or 'down 5'"*), routes `adjust_volume(delta)` to paced `KEY_VOLUP`/`KEY_VOLDOWN` (or CEC Audio System `0x05` / IR soundbar codes), and the iOS UI automatically renders crisp `- / Mute / +` step buttons instead of a misleading `0..100` slider.

---

### [SA-05] High — Fast-Path Gaps & Unspecified `Undo` State Machine
- **v1 Reference:** Sections 3.1, 6.1, 8.1
- **Problem:**
  1. Top-frequency spoken commands (`"louder"`, `"quieter"`, `"turn it up"`, `"turn it down"`, `"turn down the volume"`) without a numeric count were ambiguously split between Fast Path and LLM in v1; routing them to the LLM wastes 300–800 ms on the single most common TV interaction!
  2. v1 defines `{ "type": "undo", "target_request_id": "..." }` in Section 8.1 and an Undo UI chip in Section 3.1, **but never defines the Undo Ledger, reversibility rules, TTL, or invalidation rules**. Attempting to "undo" a `run_macro` or `launch_app` on a blind TV can corrupt state worse than doing nothing!
- **Required v2 Resolution:**
  1. Explicitly include unambiguous relative volume commands in Tier 1 Fast Path using configurable `default_volume_step` (default `3`; `"a lot louder"` -> `6`, `"a little quieter"` -> `-2`).
  2. Specify the **Bounded Undo Ledger** in Brain:
     - Retains only the **last 1 reversible action** for **30 seconds**, invalidated immediately if any subsequent mutating command runs on the same lane.
     - Reversibility table:
       - `set_volume` / `adjust_volume` -> reversible (restores captured `pre_volume` if `upnp_absolute`, or applies `-delta` if relative).
       - `set_mute` -> reversible (restores captured `pre_muted` or toggles back).
       - `switch_input` -> reversible **only** if `pre_input` had `confidence == high` (from CEC).
       - `power("off")` / `power("art_mode")` -> reversible (`power("on")`).
       - `launch_app`, `run_macro`, `type_text`, `press_keys` -> **`undo_available: false`** (offer quick `Back` / `Exit` button instead of fake undo).

---

### [SA-06] High — Blind Navigation Timing Normalization & Anchor Reset Unverified
- **v1 Reference:** Sections 3.1, 6.1, 16
- **Problem:**
  1. Humans navigating Settings during "Teach Once" pause 1.5–4 s between keypresses while reading menu labels. Replaying raw human timings makes macros agonizingly slow; naively clamping everything to 120 ms causes Tizen to drop keys on slow submenu opens!
  2. Many 2022–2026 Samsung Tizen TVs remember the **last focused item** in the Quick Settings bar, meaning `KEY_EXIT` -> `KEY_SETTINGS` does **not** always start at index 0!
- **Required v2 Resolution:**
  1. Specify **Class-Based Macro Delay Normalization** for Teach-Once: clamp directional steps (`UP`/`DOWN`/`LEFT`/`RIGHT`) to `180 ms` default and transition steps (`SETTINGS`/`MENU`/`ENTER`/`HOME`) to `500 ms` default, with a user-adjustable **Speed Preset** (`Fast 0.75×` / `Balanced 1.0×` / `Safe 1.5×`) tested live during the Teach-Once replay step!
  2. Add an explicit **Settings Anchor Determinism Test** to Phase 0 Spike (testing whether `KEY_EXIT` -> `KEY_SETTINGS` vs. `KEY_MENU` vs. `KEY_HOME` -> `KEY_EXIT` always resets cursor to position 0 after navigating to a different menu item), and document fallback to Guided Step-by-Step if a TV remembers cursor position.

---

### [SA-07] High — Optimistic PTT STT Latency & Unaccounted Samsung WS Idle Disconnects
- **v1 Reference:** Sections 6.1, 7, 13.1
- **Problem:**
  1. v1 budgets `120 ms` STT post-speech latency for PTT and `p95 ≤ 450 ms` total for Tier 1. In practice, waiting for `SFSpeechRecognizer`'s `isFinal == true` callback after `endAudio()` often takes **200–450 ms** on iOS (which alone threatens the 450 ms p95 budget before LAN + TV execution even start!).
  2. Samsung Tizen TVs drop idle `wss://:8002` sockets after ~5–15 minutes (`[UNVERIFIED]` exact timeout). Re-handshaking TLS + WS + token on the first command after watching a 20-minute show adds **200–400 ms** surprise latency!
- **Required v2 Resolution:**
  1. Specify **PTT Partial-Commit Strategy** on iOS: because `SpeechAnalyzer` / `SFSpeechRecognizer` stream live partials *while* the user is holding the button, on PTT release wait max `150 ms` for `isFinal`; if `isFinal` hasn't arrived and a non-empty volatile partial exists, commit the latest stable partial immediately (measuring both `isFinal` and partial-commit accuracy/latency in the Phase 0 iOS spike!).
  2. Add **Foreground Pre-Warm Hint (`tv_prewarm`)**: the moment the iPhone app enters `.active` (or user touches the mic button!), iOS sends a lightweight `prewarm` frame over `wss://` -> Brain checks/reconnects Samsung `:8002` WS + refreshes UPnP volume **while the user is still speaking**, completely hiding any idle-socket reconnect penalty! Also keep a 30 s WS ping keepalive while `power == on`.
  3. Split Table 13.1 latency budget transparently into **Warm Session** vs. **Cold Idle Reconnect** and include explicit Phase 0 recalibration targets if `SFSpeechRecognizer` on the owner's iOS version exceeds 150 ms.

---

### [SA-08] Medium-High — Unverified LM Link ARM64 Client Support on Pi 4
- **v1 Reference:** Sections 4.2, 6.1, 10.1
- **Problem:** v1 depicts Pi 4 `remotetv-brain` calling the RTX PRO 5000 / DGX Spark via "LAN or LM Link", but `[UNVERIFIED]` whether LM Studio's **LM Link** client daemon (`llmster` / `lms`) runs natively as a headless client on Raspberry Pi 4 ARM64 Linux! If it does not, hard-depending on LM Link on Pi 4 blocks Phase 1.
- **Required v2 Resolution:**
  1. Make Brain's provider layer strictly **standard OpenAI-compatible HTTP/HTTPS** (`POST <base_url>/chat/completions` + `Authorization: Bearer <key>`).
  2. Define two verified connectivity paths:
     - **Same Home LAN (Primary for Pi 4):** Direct LAN HTTP/HTTPS (or standard Tailscale IP) to LM Studio server (`:1234/v1`), `vLLM` (`:8000/v1`), or `llama-server` (`:8080/v1`) running on RTX PRO 5000 / DGX Spark.
     - **Cross-Network / LM Link:** Supported seamlessly whenever the host running Brain (or a local proxy on Linux/Mac/iPhone) exposes LM Link's local OpenAI-compatible proxy port; explicitly test ARM64 `llmster`/LM Link client availability on Pi in Phase 0 without making it a Phase 1 blocker!

---

### [SA-09] Medium — `overlayfs` Conflicts with App Updates, Wi-Fi Changes & `systemd-creds` + VLAN Rule Missing
- **v1 Reference:** Sections 9, 10.1
- **Problem:**
  1. Under Raspberry Pi OS `overlayfs` read-only root, `/opt/remotetv/releases`, `/etc/NetworkManager/system-connections/`, and `/var/lib/systemd/credential.secret` all sit on the read-only rootfs! Atomic symlink updates in `/opt/remotetv` and Wi-Fi credential updates would **disappear on the next reboot**, and regenerating `/var/lib/systemd/credential.secret` would make encrypted secrets in `/var/lib/remotetv` **unreadable**!
  2. v1 omits the mandatory **Home Network L2 Subnet Prerequisite** identified in the Samsung audit: Samsung TVs drop WS `:8002` connections originating from a different VLAN/subnet.
- **Required v2 Resolution:**
  1. Relocate all mutable runtime state AND atomic release directories onto the single persistent writable partition `/data` (mounted `noatime,commit=5`):
     - `/data/releases/<ver>` + `/data/current` (atomic app binary releases!)
     - `/data/state/` (config, macros, TV profile, device allowlist)
     - `/data/secrets/` (Samsung token, TLS key, LLM keys; if using `systemd-creds`, bind-mount or persist `/var/lib/systemd/credential.secret` on `/data/system/` BEFORE enabling `overlayfs`!).
     - Document an explicit maintenance helper (`remotetv-admin rw-mode`) for rare OS/Wi-Fi changes under `overlayfs`, or defer `overlayfs` enablement until after initial Wi-Fi provisioning in Phase 2.
  2. State the **Network Topology Prerequisite** prominently in Deployment & Compatibility: **Hub and Samsung TV MUST reside on the same L2 broadcast subnet/VLAN**; iPhone ideally on the same subnet (or routed with mDNS reflector / manual Hub IP).

---

### [SA-10] Medium — Multi-TV Schema Consistency, Silent `SendInputString` Failure & Missing Phase 0 Spike Tests
- **v1 Reference:** Sections 6.1, 8.1, 10.1, 16
- **Problem:**
  1. `config.yaml` uses singleton `tv:` while WebSocket payloads use `tv_id: "tv_living_room"`. Making `tvs: [ ... ]` a list keyed by `tv_id` in config, REST (`/v1/tvs/{tv_id}/...`), WS envelopes, and macros costs zero extra effort now and avoids breaking migrations for a 2nd TV.
  2. Samsung WS `SendInputString` often returns HTTP/WS `OK` even when Netflix/Hulu silently drop the text! Brain cannot detect silent failure purely from WS ACK.
  3. Phase 0 Spike in v1 missed 4 critical empirical tests discovered across the audits.
- **Required v2 Resolution:**
  1. Normalize `tv_id` consistently across `config.yaml` (`tvs:`), REST routes, WS messages, and macro records (defaulting to the single configured TV when omitted by single-TV clients).
  2. For `type_text`, route using per-app typing capability in `tv_profile.json` (`app_typing_support: { "youtube": "hid_or_ime", "netflix": "unsupported_warn", "tizen_home": "ime" }`) AND provide a 1-tap transport selector (`Auto / TV Keyboard / USB Keyboard`) on the iOS Keyboard sheet so the user can override immediately if a TV app changes behavior after an update.
  3. Add the **4 missing Phase 0 Spike tests** explicitly:
     - (a) Tizen Settings anchor cursor-reset determinism test
     - (b) Samsung WS `:8002` idle socket disconnect timeout test (15-min idle)
     - (c) Pi 4 `/dev/cec0` HPD/physical-address recovery after TV deep standby
     - (d) ARM64 `llmster` / LM Link vs. direct LAN endpoint check on Pi
