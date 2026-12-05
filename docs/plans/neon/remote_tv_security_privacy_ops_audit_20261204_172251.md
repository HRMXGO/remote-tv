# Domain Audit: Security, Privacy & Operations (`security_privacy_ops`)

- **Date:** 2026-12-04
- **Domain:** LAN pairing & authentication, TLS/pinning, secrets management, voice & AI privacy, hardware attack surface, Pi 4 operational resilience, updates, and observability
- **Status:** Feasibility & domain audit

---

## 1. Scope

Audit the end-to-end threat model, privacy boundaries, cryptographic pairing/auth design, secrets handling, and day-2 operations (reliability, updates, diagnostics) across all four nodes: **iPhone App**, **Hub (Pi 4 / future ESP32-S3)**, **Samsung TV**, and **AI Inference Host (Local Server / LM Link / Cloud)**.

---

## 2. Sources Consulted

- **Apple Platform Security & App Transport Security Docs** (`developer.apple.com`, OWASP MASVS): `NSAllowsLocalNetworking`, `NWProtocolTLS` / `SecTrust` SPKI SHA-256 certificate pinning, Keychain `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, Local Network / Microphone / Speech Recognition privacy entitlements.
- **Linux `systemd` Hardening & Credential Docs** (`freedesktop.org`, `systemshardening.com`, Pi-hole / Raspberry Pi hardening guides): `ProtectSystem=strict`, `NoNewPrivileges=yes`, `CapabilityBoundingSet=`, `systemd-creds` (`LoadCredentialEncrypted=`), `WatchdogSec=`, udev device group scoping.
- **Raspberry Pi OS Embedded Ops & Atomic Update Ecosystems** (`raspberrypi.com`, Rugix, RAUC, Mender): `overlayfs` read-only root + separate writable data partition, BCM2835 hardware watchdog (`dtparam=watchdog=on`), Pi `tryboot` A/B slot rollback.
- **LM Studio LM Link Architecture** (`lmstudio.ai`, NVIDIA DGX Spark docs): Tailscale-based end-to-end encrypted mesh tunneling for accessing home GPU servers without port forwarding.

---

## 3. Current State of the Art and Constraints

### 3.1 Threat Model (Home LAN Reality)

A home Wi-Fi network is **not a fully trusted boundary** (guests, smart plugs, compromised IoT appliances, rogue browser tabs attempting DNS rebinding / SSRF against `192.168.x.x` or `*.local`).

| Threat Vector | Impact if Unmitigated | Concrete Mitigation |
| :--- | :--- | :--- |
| **Unauthenticated LAN control of Hub** | Any guest device, compromised IoT gadget, or malicious webpage (via DNS rebinding/CSRF) can control TV, blast volume to 100, or inject USB HID keystrokes | **Mandatory TLS 1.3 + Per-Device Auth Token** on every Hub endpoint; reject plain HTTP (except optional captive/setup probe returning only non-sensitive metadata); strict `Origin` check on WebSockets (reject browser origins); bind pairing window to explicit physical/CLI activation (5-min TTL) |
| **USB HID "BadUSB" Escalation** | If Hub is compromised or plugged into a PC instead of a TV, HID can type arbitrary OS commands | Strict Brain↔Executor auth (Unix socket `0600` when co-located, or mTLS when split onto ESP32-S3); Executor accepts ONLY structured HID usage IDs, rate-limited, no shell access on Executor |
| **MITM / Rogue Hub Spoofing on LAN** | Attacker advertises spoofed `_remotetv._tcp` Bonjour service to harvest iPhone auth tokens or voice transcripts | **QR Code Out-of-Band TOFU SPKI Pinning:** iPhone pins Hub's ECDSA P-256 / Ed25519 certificate SPKI SHA-256 during QR pairing; rejects any cert mismatch unconditionally |
| **Cloud / AI Eavesdropping on Household Audio** | Continuous room audio or voice recordings leaked to cloud providers | **100% On-Device STT default** (`SpeechAnalyzer` / `SFSpeechRecognizer` on-device); zero raw audio leaves iPhone; explicit PTT/tap trigger (never always-listening wake word!); local AI mode guarantees **zero WAN egress** |
| **Secret Leakage (Samsung Token, LLM API Keys, LM Link Keys)** | Credential theft from SD card, git commits, or exported debug logs | Encrypt/restrict secrets on Hub (`0600` owned by service user, `systemd-creds` where supported); iOS Keychain `ThisDeviceOnly`; mandatory **automated log redaction middleware** stripping tokens, API keys, and optional transcripts |
| **DNS Rebinding / Cross-Site WebSocket Hijacking (CSWSH)** | Malicious website open in Safari on user's phone sends commands to `wss://hub.local` | Require explicit `Authorization: Bearer <token>` header (or signed challenge-response in first WS frame — NOT cookies!), reject requests with non-empty browser `Origin` header |
| **Lost / Stolen Paired Phone** | Unauthorized TV access on home Wi-Fi | Per-device unique `device_id` + hashed token (`SHA-256` / Argon2id) on Hub; single-command revocation (`remotetv-cli devices revoke <id>`) without re-pairing TV or other family phones |
| **Indirect Prompt Injection via TV Metadata** | Malicious app name or media title tricks LLM into destructive actions | Strict input sanitization on TV metadata + hard policy enforcement in Brain code (closed key enum, volume clamp, no speculative Settings traversal) |

### 3.2 Pairing & Authentication Protocol (No Public CA Required)

Public CA certificates (Let's Encrypt) are brittle on private LAN IPs (`192.168.x.x` / `.local`) and require external DNS/internet. Instead, use a **HomeKit/Matter-inspired local PKI + QR TOFU flow**:

1. **Hub First Boot:** Generates a persistent self-signed **ECDSA P-256 TLS keypair** (valid 10 years, SANs including `<hub-id>.local` and RFC 1918 IP handling via SPKI pin rather than hostname CA trust) stored in `/var/lib/remotetv/tls/` (`0600`).
2. **Pairing Window Activation:** Owner triggers pairing via CLI (`remotetv-cli pair`) or physical momentary button on Pi GPIO / Hub setup page. Hub generates a **128-bit single-use `pairing_secret`** (expires in **5 minutes** or after 1 successful pair; rate-limited to 5 attempts).
3. **QR Code Payload:**
   ```json
   {
     "v": 1,
     "hub_id": "hub_01j...",
     "host": "remotetv-livingroom.local",
     "ip_hint": "192.168.1.42",
     "port": 8443,
     "spki_sha256": "<base64url_sha256_of_hub_public_key>",
     "pair_secret": "<base64url_128bit_nonce>"
   }
   ```
   *(Fallback manual entry: 8-character Crockford Base32 short code + visual 6-char fingerprint verification if camera unavailable.)*
4. **Handshake (`POST https://<hub>:8443/v1/pair`):**
   - iOS `NWConnection` / `URLSession` verifies server TLS certificate **SPKI SHA-256 == `spki_sha256` from QR**.
   - iOS sends `{ "pair_secret": "...", "device_name": "Pedro's iPhone", "client_pubkey": "<ed25519_pub>" }`.
   - Hub verifies `pair_secret` (constant-time compare), invalidates it immediately, issues a per-device **`client_id`** + 256-bit **`session_token`** (storing ONLY `SHA-256(session_token)` in `/var/lib/remotetv/devices.json`), and returns `{ "client_id", "session_token", "hub_capabilities" }`.
   - iOS stores `spki_sha256`, `client_id`, and `session_token` in **iOS Keychain** (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, plus App Group access group if Control Widgets are enabled).
5. **Subsequent Connections (`wss://<hub>:8443/v1/ws`):**
   - TLS 1.3 validated against Keychain-pinned `spki_sha256`.
   - Client authenticates via `Authorization: Bearer <session_token>` header (or signed Ed25519 challenge-response over first WS frame for zero bearer-token replay over memory dumps; **Open Decision** below!).
6. **Split Brain ↔ Executor Auth (When Executor Moves to Separate Pi/ESP32-S3):**
   - Co-located on Pi 4: Unix domain socket `/run/remotetv/executor.sock` (`0660`, owned by `remotetv-exec:remotetv`).
   - Network-split (Linux/DGX Brain ↔ ESP32-S3 Executor): **TLS 1.3 + Pre-Shared mTLS Client Cert (or SPKI-pinned TLS + HMAC/Bearer token)** over LAN, provisioned via the same QR/BLE onboarding flow.

### 3.3 Privacy Architecture (Voice, Transcripts, Telemetry)

| Data Type | Storage / Retention | Leaves Home LAN? | User Controls |
| :--- | :--- | :--- | :--- |
| **Raw microphone audio** | Volatile RAM only on iPhone during PTT/listening; discarded immediately | **NEVER** (with default on-device STT) | Standard iOS mic permission; visual active-mic indicator |
| **Text transcripts** | Ephemeral in-memory ring buffer (last 3 turns, 60 s TTL) on Brain | **NO** in Local AI mode (RTX PRO 5000 / DGX Spark LAN, or E2EE LM Link); **YES** ONLY when user explicitly selects Cloud AI provider | Explicit "Local Only (No Cloud)" master switch; optional debug transcript logging (OFF by default!) |
| **TV state & macros** | Local JSON/SQLite on `/var/lib/remotetv/` | Minimal current state sent to Cloud LLM ONLY in Cloud AI mode | Sanitized before prompt injection; full local export & wipe command |
| **Samsung TV pairing token & API keys** | Encrypted/0600 on Hub `/var/lib/remotetv/secrets/` | Cloud API key sent only to its configured provider | Auto-redacted from all logs and diagnostic bundles |

### 3.4 Pi 4 Operations, Reliability & Observability

A TV hub lives plugged into a power strip behind a TV and **will** get hard-unplugged, survive router reboots, and run unattended for months.

1. **Filesystem & Power-Loss Immunity:**
   - Partition layout on SD card: `/boot/firmware` (FAT32, RO), `/` rootfs (ext4 mounted under **Raspberry Pi OS `overlayfs` read-only**), and a dedicated persistent data partition `/var/lib/remotetv` (ext4, `noatime,commit=5`, atomic temp-file + `fsync` + `rename` writes for state/tokens/macros!).
   - Zero continuous log writes to SD card: journald configured `Storage=volatile` (RAM ring buffer, max 32 MB) with optional export on demand!
2. **Process Hardening (`systemd`):**
   - Dedicated system users: `remotetv-brain` (network-only, zero hardware device access!) and `remotetv-exec` (minimal device groups `video`/`input`/`lirc` via udev rules for `/dev/cec0`, `/dev/hidg*`, `/dev/lirc0`, zero WAN access!).
   - Unit flags: `ProtectSystem=strict`, `ProtectHome=yes`, `PrivateTmp=yes`, `NoNewPrivileges=yes`, `ReadWritePaths=/var/lib/remotetv /run/remotetv`, `Restart=always`, `RestartSec=2s`, `WatchdogSec=30s`.
   - Note on `DynamicUser=yes`: avoid mixing `DynamicUser=yes` with persistent `/var/lib/remotetv` ownership + hardware udev groups unless using `StateDirectory=` cleanly; static dedicated unprivileged system users (`remotetv-brain`, `remotetv-exec`) give deterministic udev permissions for `/dev/cec0`, `/dev/lirc0`, `/dev/hidg0` with zero privilege creep!
3. **Hardware Watchdog:**
   - Enable BCM2835 watchdog (`dtparam=watchdog=on` in `/boot/firmware/config.txt`, `RuntimeWatchdogSec=15s` in `/etc/systemd/system.conf`). Automatically power-cycles a hung kernel/NIC in 15 s.
4. **Updates & Rollback Strategy:**
   - **Phase 1 (Prototype / Personal Use):** Signed release tarballs/deb packages deployed via atomic symlink swap (`/opt/remotetv/current` -> versioned release dir) + systemd post-start health check (`curl --unix-socket ... /healthz` within 15 s); if unhealthy, auto-rollback to previous symlink!
   - **Phase 3 (Appliance / Multi-Home Rollout):** A/B rootfs partitions using Raspberry Pi native **`tryboot`** with **Rugix** or **RAUC** (cryptographically signed images + automatic boot-failure fallback).
5. **Observability & Diagnostics:**
   - Structured JSON logs (`journald` volatile RAM buffer) with correlation `request_id` propagated from iOS -> Brain -> LLM -> Executor -> Samsung TV!
   - Local health endpoint (`GET /v1/health` authenticated): reports component statuses (`tv_ws`, `tv_upnp`, `cec`, `ir`, `hid`, `llm_primary`, `llm_fallback`), rolling p50/p95 latencies, reconnect counts, Pi CPU temp, and `vcgencmd get_throttled` undervoltage flags!
   - One-tap **Redacted Diagnostic Bundle** export from iOS app (pulls last 500 structured events + TV capability probe + hardware health, guaranteed stripped of tokens, API keys, and raw transcripts unless user explicitly checks "Include recent commands").

---

## 4. Required Design Elements

1. **QR + TOFU SPKI-Pinned TLS 1.3 Pairing** with 5-minute single-use pairing secret, per-device hashed tokens, and individual device revocation.
2. **Privilege Separation Between Brain and Executor** (`remotetv-brain` has LAN/AI access only; `remotetv-exec` has `/dev/cec0`, `/dev/lirc0`, `/dev/hidg*` access only; communication over `0660` Unix socket or mTLS).
3. **Privacy-First Defaults:** On-device iOS STT, "Local-Only Mode" enforcing zero WAN egress, zero persistent transcript storage by default, automated secret redaction middleware.
4. **Appliance-Grade Pi 4 Resilience:** `overlayfs` read-only root + persistent `/var/lib/remotetv` atomic writes + volatile journald + BCM2835 hardware watchdog + rollback-safe updates.
5. **End-to-End Request Correlation (`request_id`) & Health Telemetry** spanning iOS -> Brain -> LLM -> Executor -> TV.

---

## 5. First-Degree Consequences

- Eliminates the #1 consumer IoT security pitfall (unauthenticated HTTP LAN APIs vulnerable to guest devices and browser DNS rebinding) without needing cloud accounts, dynamic DNS, or public CA certificates.
- Separating `remotetv-brain` and `remotetv-exec` enforces the exact OS privilege boundary needed to mitigate USB HID "BadUSB" risk AND mirrors the future Pi 4 -> ESP32-S3 hardware split.
- `overlayfs` + volatile logs + hardware watchdog turns a fragile SD-card Pi into a pull-the-plug-safe appliance.

---

## 6. Second-Degree Consequences

- **Compatibility:** Self-signed SPKI pinning requires custom TLS delegates in iOS (`NWProtocolTLS` / `URLSessionDelegate`) and precludes accessing the Hub API casually from a stock web browser without a cert warning (by design! CLI/iOS app are the intended clients). If a local web setup UI is desired on first boot, either serve a strictly read-only pairing QR page or run setup via CLI/BLE.
- **Security:** If the Hub's SD card persistent partition is physically stolen, plaintext API keys on `/var/lib/remotetv` could be read unless encrypted with `systemd-creds` (note: Pi 4 has NO hardware TPM 2.0 by default, so `systemd-creds` host-key encryption relies on `/var/lib/systemd/credential.secret` on the filesystem — honest threat model: protects against casual backup leaks/log dumps, NOT physical SD-card extraction by an attacker with root/physical access!). Document this limitation transparently rather than claiming TPM-grade hardware sealing on a stock Pi 4!
- **Performance:** TLS 1.3 session resumption on persistent `wss://` adds < 1 ms per command after the initial ~25 ms handshake; SPKI SHA-256 verification adds < 0.5 ms on iPhone Apple silicon.
- **Failure Modes:**
  - *Hub cert regenerated after SD re-flash:* All paired iPhones immediately reject connections with `CERT_PIN_MISMATCH`! Mitigation: iOS displays a clear, non-scary security modal explaining *"Hub identity changed (expected if Hub was reset/re-flashed; suspicious otherwise)"* requiring explicit QR re-pairing (never silent auto-accept!).
  - *Clock skew on Pi 4 (no onboard RTC battery!):* After a power outage without NTP yet synced, Pi 4's clock jumps back to build/fake-hwclock time, which can break standard TLS certificate `notBefore` validation for outbound Cloud LLM API calls AND iOS TLS validation! Mitigation: generate Hub self-signed cert with `notBefore` backdated safely (e.g., `2025-01-01`), wait for NTP sync before flagging Cloud LLM errors, and note that Pi 5 has an RTC header whereas Pi 4 relies on `systemd-timesyncd` + `fake-hwclock`.
  - *RAM exhaustion on `overlayfs` tmpfs:* Runaway temp files or unbounded logs fill RAM and crash the Pi. Mitigation: cap `journald` to 32 MB volatile, bound in-memory trace buffers to fixed ring sizes, monitor `df -h /` in health checks.
- **Support:** Redacted diagnostic bundles make debugging remote issues (Samsung firmware drift, CEC dropouts, LLM timeouts) fast without exposing the owner's API keys or home transcripts.
- **Rollout:** Start with atomic symlink rollback + systemd hardening in Phase 1; add `overlayfs` + hardware watchdog before declaring "living-room ready" (Phase 2); evaluate Rugix/RAUC `tryboot` A/B only if distributing images to multiple units (Phase 3+).

---

## 7. Open Decisions

1. **Auth Mechanism After TLS Pinning:** Simpler `Authorization: Bearer <256-bit token>` over SPKI-pinned TLS 1.3 vs. per-connection Ed25519 signed challenge-response / mTLS client certificates.
2. **Pairing Trigger UX on Headless Pi 4:** SSH/CLI (`remotetv-cli pair` prints ASCII QR) vs. momentary GPIO pairing button + ephemeral BLE GATT pairing beacon (BlueZ on Pi 4 -> identical UX to ESP32-S3 BLE provisioning!).
3. **LLM Telemetry & Transcript Retention:** Default strictly to zero transcript persistence (metrics/tool-names only), or allow an explicit opt-in "Local Eval Capture Mode" saving `(transcript, tool_calls, user_thumbs_up_down)` locally on `/var/lib/remotetv/evals/` to continuously improve the eval set?
4. **Update Channel for Prototype vs. Appliance:** Manual `git`/signed-binary deploy with atomic symlink rollback (Phase 1) vs. full A/B `tryboot` image pipeline (Rugix/RAUC) from the start.

---

## 8. Recommended Tests and Diagnostics (Including Security & Ops Spike)

### Security & Resilience Spike (Target: 2 Hours)
1. **TLS Pinning Negative Tests:** Verify iOS app **accepts** Hub with matching QR SPKI SHA-256 and **hard-rejects** (a) a different self-signed cert on the same IP, (b) an expired pairing secret (> 5 min), (c) a reused pairing secret, and (d) a revoked `session_token`.
2. **Browser Origin / CSWSH Rejection Test:** Attempt WebSocket upgrade from a local HTML page (`Origin: http://evil.test`) and confirm Hub responds `403 Forbidden`.
3. **Secret Redaction Audit Test:** Trigger deliberate failures across Samsung WS, Cloud LLM (`401`), and Executor; export diagnostic bundle and run automated grep assertions verifying zero occurrences of `session_token`, `tv_token`, `api_key`, or test transcript strings.
4. **Pi 4 No-RTC Cold-Boot & Power-Pull Test:** Boot Pi 4 with WAN disconnected (simulated NTP unavailable) and verify local Hub TLS + iOS pairing + Samsung LAN + Fast Path + Local LLM all work with zero clock-skew TLS failures; pull power 5× under `overlayfs` and verify clean recovery and `RuntimeWatchdogSec` reset trigger (simulated hang via `kill -STOP`).
