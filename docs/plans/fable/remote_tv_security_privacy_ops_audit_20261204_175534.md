# Remote TV: security, privacy and operations audit

Domain audit 5 of 5. Desk research only.

**Evidence legend.** **[V]** = confirmed in a cited source read during this audit. **[U]** = unverified; a design assumption to confirm in review or the spike.

## 1. Scope

Pairing and authentication on the home LAN, secrets, voice and behavioural privacy, updates, observability, and the operational realities of an always-on device that can inject keystrokes into a TV.

## 2. Sources consulted

| # | Source | Used for |
|---|---|---|
| P1 | Home Assistant `samsungtv` docs, https://www.home-assistant.io/integrations/samsungtv | Access-notification setting, subnet limit |
| P2 | Samsung IP Control worksheet, https://image-us.samsung.com/SamsungUS/samsungbusiness/tv-ci-resources/Samsung-IP-Control.pdf | On-TV "Allow" pairing as the TV's only gate |
| P3 | SmartThings token docs and PAT change, https://developer.smartthings.com/docs/service-integrations/token-management , https://community.smartthings.com/t/changes-to-personal-access-tokens-pat/292019 | Cloud token lifetime and refresh |
| P4 | Apple local-network and multicast guidance (see iOS audit I1, I2) | iOS permission model |
| P5 | LM Studio LM Link docs, https://lmstudio.ai/docs/lmlink | Encrypted remote access to local models |
| P6 | ESPHome `hdmi_cec` and Espressif docs (see hardware audit H4, H5) | Dongle hardening features |
| P7 | Anthropic API reference bundled with Claude Code | Data-retention notes that affect provider choice |

## 3. State of the art and constraints

### 3.1 What we are protecting

| Asset | Why it matters |
|---|---|
| Control of the TV | The hub can type and press anything, including purchases, account changes and settings that cut it off |
| Samsung pairing token | Lets any LAN device control the TV as us |
| SmartThings OAuth tokens (if used) | Scope is by device type, not a single TV; a leak can reach other devices in the home [U] |
| LLM API keys | Money and account abuse |
| Voice audio and transcripts | Personal; may capture bystanders |
| Command and viewing history | Reveals habits |
| Hub network credentials | A foothold on the home network |

### 3.2 Who might attack

1. Another device or guest on the LAN.
2. A web page open in a browser on the LAN, attacking the hub's HTTP interface (cross-site requests, DNS rebinding).
3. Someone with physical access to the hub (SD card removal).
4. A malicious or compromised update.
5. A cloud provider or its logs.
6. Untrusted text reaching the LLM (app names, on-screen text fields).
7. A previously paired phone that should no longer have access.

### 3.3 Fixed facts from other audits

- The TV's own "Allow" prompt is its only gate; ports 8001/8002 are open to the LAN whether or not our product exists [V] P1, P2.
- "First time only" access notification is needed for a stable experience; it makes the stored token long-lived [V] P1.
- SmartThings personal tokens now expire in 24 hours; an OAuth app with refresh tokens is required for durable use [V] P3.
- iOS requires explicit user permission for local-network access and a restricted entitlement for multicast or broadcast [V] P4.
- The brain must be on the TV's subnet [V] P1. Remote access therefore means reaching the hub, not the TV.

## 4. Required design elements

### 4.1 Phone to hub

1. **Transport:** TLS 1.3 only. The hub generates a key pair and self-signed certificate at first boot. The app pins the certificate's public-key hash obtained at pairing. No plaintext listener.
2. **Pairing:** opened only by proof of physical presence (a button on the hub, a command on its console, or an already-paired owner phone). The hub presents a QR code containing its identity, certificate hash and a one-time secret (128 bits, single use, 5 minute life). Display options: on the TV through the hub's own HDMI output, or on the hub console during development.
3. **Per-device credential:** each phone receives its own credential stored in the iOS Keychain (this device only). Devices can be listed and revoked individually.
4. **Roles:** owner (can pair others, change providers, see logs) and member (can control). A guest role with expiry is desirable.
5. **Browser-borne attacks:** every endpoint requires the credential; reject unknown `Host` headers and all cross-origin requests; no cookies.
6. **Rate limits:** on pairing attempts, authentication failures and key injection.

### 4.2 Hub to TV and cloud

7. **Secrets at rest:** Samsung token, OAuth tokens and API keys in a root-owned secrets directory readable only by the brain's service user. Never in logs or diagnostic bundles.
8. **Least privilege:** brain and executor run as separate unprivileged users; the executor alone may open the HID, CEC and IR devices; the executor's socket is local-only on the Pi.
9. **Executor command safety:** every command carries an expiry so queued keys are dropped, not replayed late; a flush command; a maximum key rate.
10. **Cloud egress allowlist:** the brain may contact only configured provider hosts. "Local only" mode empties the cloud list.
11. **Minimal prompt data:** utterance, coarse TV state and catalog names only. No device identifiers, addresses, account names or typed passwords.

### 4.3 Model safety

12. **Closed tool set**, strict schemas, validator in code.
13. **Risk tiers enforced by the dispatcher:** high-risk actions need an on-phone confirmation regardless of what the model says. Draft high-risk list: purchases and rentals, PIN entry, account sign-in or sign-out, factory or network reset, deleting apps, changing network or developer settings.
14. **Keyboard passthrough is not logged** (length only) and never sent to an LLM.

### 4.4 Privacy defaults

15. Speech-to-text on the phone by default. Audio is never stored.
16. Transcripts and action history are kept on the hub only, in a bounded ring (proposed 7 days), with a user-visible off switch and a delete button.
17. No telemetry leaves the home unless the user opts in.
18. Push-to-talk only. No always-listening microphone in this plan.

### 4.5 Operations

19. **Updates:** signed releases. Prototype: a pinned release channel with a manual command. Product: image-based A/B updates with rollback on the hub; signed OTA with secure boot and anti-rollback on the dongle [U for exact tooling].
20. **Version compatibility:** app and hub exchange protocol versions; each supports the current and previous version; a clear "update required" screen.
21. **Observability:** structured logs with a request ID that spans phone, brain, executor and TV; per-stage timestamps; per-channel success counters; health endpoint; all local.
22. **Diagnostics bundle:** exportable from the app, redacted by construction (allowlist of fields, not a blocklist).
23. **Backup and reset:** export and import of hub configuration (profiles, macros, aliases) without secrets; a factory reset that wipes secrets and tells the user to remove the hub from the TV's device list.
24. **Time:** the hub needs correct time for TLS and logs; note that kernel CEC timing is sensitive to aggressive clock slewing [V, hardware audit H3].

## 5. First-degree consequences

- A device on the LAN cannot command the hub without a credential minted through physical-presence pairing.
- A stolen hub yields the Samsung token and any API keys on its storage. The response is revocation: remove the hub from the TV's device list and rotate keys.
- The owner's voice never leaves the phone by default. Text commands leave the home only when a cloud provider is selected and the fast path declines.

## 6. Second-degree consequences

- **Compatibility:** certificate pinning means a hub reset breaks every phone's pairing; re-pairing must be quick and clearly explained.
- **Security versus convenience:** a static QR printed on a dongle is convenient and weaker than a code shown on demand; pairing must still require a button press.
- **Performance:** TLS session resumption matters for fast reconnects; mutual TLS adds implementation cost on iOS compared with a bearer credential.
- **Failure modes:** clock skew breaking TLS; SD card corruption losing the token and macros; a revoked phone still holding a live connection (revocation must drop sessions); a household member locking others out; the cloud provider being down.
- **Support:** "why does my TV keep asking me to allow the remote" (access notification), "it stopped working after I changed routers" (hub address, TV subnet).
- **Legal and policy:** the Samsung local API is undocumented for third parties; product naming must respect trademarks; App Store privacy labels must match actual data flows; an HDMI connector on a commercial dongle requires licensing (hardware audit).
- **Rollout:** start as a single-household developer install with console pairing; add on-TV QR pairing, roles and signed updates before any second household.

## 7. Open decisions

| ID | Decision | Options | Needed to decide |
|---|---|---|---|
| SEC-1 | Phone credential type | Random bearer token over pinned TLS; key-bound proof (device key signs a challenge); TLS client certificates | Threat appetite; iOS implementation effort |
| SEC-2 | Pairing display | QR on the TV via hub HDMI; console only (prototype); printed label plus button (dongle) | Hardware form factor |
| SEC-3 | Remote access from outside the home | None; owner-managed VPN (for example Tailscale); vendor relay | Demand; trust model |
| SEC-4 | History retention default | Off; 24 hours; 7 days | Owner preference |
| SEC-5 | Samsung access-notification recommendation | "First time only" (usable) vs "Always" (stricter) | Usability test |
| SEC-6 | SmartThings integration and its token scope | Off; opt-in | Samsung audit SAM-2 |
| SEC-7 | Hub storage encryption | None (documented risk); encrypted secrets partition | Whether the product hub has a hardware key store |
| SEC-8 | Opt-in telemetry and community profile sharing | None; opt-in | Product stage |
| SEC-9 | High-risk action list and confirmation style | Draft list above; tap vs device passcode | UX test |
| SEC-10 | Update mechanism for the product hub | A/B images; containers; package manager | Final hardware choice |

## 8. Recommended tests and diagnostics

**Security tests (before any second household):**

1. From an unpaired LAN host: port scan the hub; attempt every endpoint without a credential; attempt pairing without the physical-presence step. Expect refusal everywhere.
2. From a browser on the LAN: scripted cross-origin and DNS-rebinding attempts against the hub. Expect failure.
3. Replay a captured pairing QR after expiry or after use. Expect failure.
4. Revoke a phone while it is connected. Expect the session to drop within 1 second and reconnection to fail.
5. Inspect a diagnostics bundle and a week of logs for secrets, typed text and audio. Expect none.
6. Prompt-injection probes: app names and text-field contents containing instructions; requests to perform high-risk actions phrased indirectly. Expect confirmation gates to hold.
7. "Local only" mode with a network capture on the hub's uplink. Expect zero connections to cloud provider hosts.
8. Pull power during an update. Expect a bootable hub.

**Feasibility item for the spike:** confirm on the owner's TV that a token survives reconnects with access notification set to "First time only", and what the TV shows when an unknown client attempts to connect (Samsung audit S1 step 3).

**Standing diagnostics:** authentication failure counter with alerting in the app; list of paired devices and last-seen times; update status; storage health.
