# Remote TV: second audit of plan v1

Audited file: `remote_tv_20261204_180119_v1.md`. Audited against the five domain audits in this folder (timestamp `20261204_175534`) and `docs/plans/BRIEF.md`.

## Method

Two passes, kept separate so the second is not anchored on the first:

- **Pass A, traceability (plan author).** Every "required design element", second-degree consequence and open decision in each audit was checked against v1: covered, partly covered, or missing. The author also re-read v1 for targets and tests that cannot be met or measured as written.
- **Pass B, adversarial read (independent reviewer).** A separate reviewer agent was given only the brief, v1 and the five audits, with no access to Pass A, and asked to attack cross-domain interactions, living-room failure modes, unrealistic assumptions, contradictions and interface gaps. Its findings are in Part E, marked with their origin.

Severity: **Blocker** = v1 would fail or mislead if built as written. **Major** = a needed behaviour, interface or test is missing or wrong. **Minor** = omission that is cheap to fix.

## Part A. Traceability summary

| Audit | Required elements | Covered | Partly | Missing | Open decisions carried into v1 |
|---|---|---|---|---|---|
| Samsung TV control | 12 | 5 | 6 | 1 | 3 of 6 |
| Hub hardware | 9 | 7 | 2 | 0 | 3 of 7 |
| iOS app and UX | 13 | 8 | 3 | 2 | 4 of 8 |
| AI layer | 11 | 9 | 2 | 0 | 8 of 10 |
| Security, privacy, operations | 24 | 16 | 5 | 3 | 6 of 10 |

The audits list 41 open decisions; v1 carries 24 of them, folded into 18 entries. Part C lists the ones v1 dropped or closed without saying so (IOS-8, the UI framework choice, is not blocking and is left out of Part C).

## Part B. Findings from Pass A

### Blockers

**F-01. The power-on sequence breaks its own CEC rule.**
Where: v1 §6.4 step 1, §5.3. v1 gathers evidence first, including a CEC power-status query, and then sends Image View On. The hardware audit (3.3) records the kernel guidance that Image View On must be the *first* message, because some displays do not wake if they receive anything else first. Any CEC polling while the TV is believed asleep has the same problem.
Resolution: never transmit on CEC while the TV is believed to be in standby, except the wake message. Use non-CEC evidence before the wake (REST reachability, USB bus state, passive listening to the CEC bus). Query CEC status only after the wake message. The spike must determine whether the Samsung set has this quirk at all.

**F-02. Waking by CEC may leave the TV on the hub's blank HDMI input.**
Where: v1 §5, §6.4. A CEC source that wakes a TV commonly becomes the active input. v1 never says what the hub's HDMI output shows or where the TV should land after a wake. A hub reboot or update could also trigger an automatic input switch on TVs that follow newly active sources.
Resolution: add a "landing policy" (Home, last app, or a named input) that the brain enforces and verifies after every wake. The hub never announces itself as the active source except to show the pairing screen, and releases the bus afterwards. The hub's output shows a neutral status screen in case the TV lands there. Add to spike S2: record where the TV lands after a CEC wake, a WoL wake and an IR wake.

**F-03. External audio systems invalidate the volume design.**
Where: v1 §4 routing table, §8.2. Many living rooms use a soundbar or receiver over ARC/eARC or optical. Then UPnP volume on the TV may not reflect or control what the person hears, absolute volume may be unavailable, and "verification by UPnP" is wrong. v1 has no notion of the audio output device.
Resolution: add the audio output to the state model and the probe. Volume tools route by output: TV speakers use UPnP; a CEC audio system uses TV volume keys (which the TV forwards) and reads back through CEC audio status where available; otherwise volume is relative-only and the UI says so. Add a soundbar case to spikes S1 and S2.

**F-04. The risk gate promises more than a blind system can deliver.**
Where: v1 §3, §8.2, §9. v1 says purchases need confirmation. The dispatcher can gate named targets (a path called "factory reset"), but it cannot know that pressing OK right now confirms a rental, because nothing can see the screen.
Resolution: state the limit honestly. Gate what can be known: named paths and macros, text typed into fields the app marks sensitive, and model-originated plans that press OK or Enter outside a stored path. Add context heuristics (foreground app is a store or payment-capable app). Recommend the TV's own purchase PIN during onboarding as the real control. Record the residual risk.

**F-05. The headline voice latency goal rests on an unmeasured number.**
Where: v1 §1 G1, §13.3. The budget assumes 150 to 300 ms for speech finalization. The iOS audit cites reports of about 2 seconds. If spike S5 fails its bar, G1 is unreachable and v1 has no plan B.
Resolution: make the goal conditional and add a decision tree to Phase 0: (a) the default engine passes; else (b) commit early on a stable partial transcript for a whitelisted set of safe commands; else (c) streaming recognition on the owner's server; else (d) restate the goal with the owner. Define "stable partial" and which commands are safe to commit early.

**F-06. Two reliability tests cannot be run as written.**
Where: v1 §1 G3, §13.1, §13.4. "200 trials including overnight standby" would take months if overnight trials are meaningful. A nightly run of 20 power cycles on a family's only TV is not realistic and adds thousands of power cycles a year.
Resolution: stratify the power-on test (many short-standby trials automated in a day, a smaller 1-hour set, and one overnight trial per night over two weeks), report the result with a confidence interval, and state what the sample can and cannot prove. Run hardware-in-the-loop tests in owner-approved windows with a daily cap.

### Major

**F-07. Tools are undefined when state is unknown.** `mute(on)` and `power(state)` assume readback. Without UPnP, without the executor, or on older sets, only toggles exist. Resolution: every tool declares its behaviour under unknown state: act idempotently where a discrete channel exists; otherwise send the toggle, report "toggled, state unknown", or ask.

**F-08. Hub API gaps.** Missing: a reply message for confirmations and questions; a one-shot authenticated HTTPS command for Siri phrases, widgets and Shortcuts, where holding a WebSocket is impractical; a manual trigger for keyboard passthrough; press-and-hold and auto-repeat semantics with backpressure; rules for two phones at once. Resolution: add them to the interface table.

**F-09. Samsung connection lifecycle is not designed.** Missing: what happens when the token is rejected or the TV asks for permission again; rediscovery when the TV's address changes; a pre-check for same subnet, guest Wi-Fi and client isolation; the IP Remote and Eco settings from Samsung's own worksheet. Resolution: add a connection manager state machine and extend the onboarding checklist and the connection doctor.

**F-10. The "two-minute probe" cannot contain what the audits put in it.** It mixes instant checks, checks a human must watch, and standby tests that take hours. Resolution: three probes: quick automatic (seconds), assisted (a few minutes with yes/no taps), and longitudinal (power-on statistics gathered over the first week).

**F-11. Text entry logic is underspecified.** The keyboard-open events are unverified; an attached USB keyboard may suppress the on-screen keyboard and with it the network text path. Resolution: a per-app "text method" learned at first use and stored in the profile (network text, HID typing, or neither), a manual passthrough button, and a spike step that tests the two channels together.

**F-12. No semantics for a plan that fails half-way, and a success metric that cannot be measured.** A blind key cannot be verified, so "95% of requests succeeded" (definition of done 4) has no measurement. Resolution: results distinguish *verified*, *sent (unverifiable)* and *failed*; a failed plan stops, reports the steps that ran, and offers manual controls; the success metric becomes "no correction or 'didn't work' within 30 seconds", plus a verified-success rate for actions that have a signal.

**F-13. The hub is a single point of failure with no resilience design.** No watchdog, no storage-wear plan for an SD card holding a database, no backup and restore, no power-loss behaviour, and a Pi 4 has no battery clock. Resolution: service watchdogs, write-light storage, configuration export, LAN functions that do not depend on wall-clock time, and an explicit "hub unreachable" experience in the app.

**F-14. Updates and version compatibility are named in Phase 5 but not designed.** Resolution: add the update path for the prototype and the product, and the app-hub compatibility rule, to deployment.

**F-15. The beta contradicts the risk table.** Phase 5 expects three outside households to onboard without help, while the risk table says Pi wiring is too fiddly for anyone but the owner. Pairing in software-hub mode also has no physical-presence step. Resolution: beta households receive a pre-flashed software hub (power and network only), or a pre-assembled kit; define pairing for software-hub mode.

**F-16. Conversation context is undefined.** "Louder", "again", "go back" and "undo" need the last action and entities. Resolution: a small, time-limited context (last action, last entities) available to both tiers; no long history.

**F-17. The TV's own sound will be in the microphone.** Resolution: optional "duck while listening" (lower or mute TV audio while the talk control is held, using an idempotent setter, restore on release); make it an open decision; include TV-noise conditions in the speech spike.

**F-18. WoL has two owners.** Brain drivers and executor both list it. Resolution: the brain sends WoL when it is on the TV's subnet; the executor's WoL exists for the dongle era, when the brain may not be.

**F-19. The schedule has no critical path or cut lines.** Resolution: mark each scope item must, should or could; give ranges; say what is cut first.

**F-20. Cost is not quantified.** The brief asks that cost-affecting choices stay explicit. Resolution: add a prototype bill of materials estimate and a per-command inference cost model with its assumptions.

**F-21. The eval set is text-only.** Speech errors and the router interact. Resolution: add a recorded-audio set (about 50 clips, quiet and with TV noise) scored end to end.

**F-22. The app grid has no data source when the TV will not list its apps.** Resolution: curated catalog probed by app ID, bundled icons for common apps, user-added entries.

**F-23. Traffic to self-hosted models is plain HTTP on the LAN by default.** Resolution: say so; offer LM Link or an owner-managed encrypted tunnel; support provider API keys.

### Minor

- **F-24.** Accessibility, optimistic UI with haptics, manual hub address entry and an App Review demo mode are in the iOS audit and absent from v1.
- **F-25.** Frame-TV power semantics, the hub's CEC display name, and the scope of IR learning (TV only, or other devices) are not stated.
- **F-26.** Prompt hygiene from the AI audit (caps on injected lists, byte-stable prefix, minimal data) is not in v1.
- **F-27.** The brief's seven hard problems are not mapped to plan sections, which makes coverage hard to check.
- **F-28.** Use of the Samsung remote at the same time (state drift, interrupted macros) is not addressed.

## Part C. Open decisions v1 closed or dropped without saying so

| Audit ID | Decision | What v1 did |
|---|---|---|
| SAM-4 / SEC-5 | Access-notification recommendation | Chose "First time only" in the checklist |
| SAM-5 | Investigate Samsung's integrator IP Control protocol | Dropped |
| SAM-6 | Support for 2014 to 2016 sets | Closed as a non-goal without listing it |
| HW-4 | Hub on Ethernet or Wi-Fi | Stated a preference only |
| HW-5 | IR emitter required or optional | Dropped |
| HW-6 | Dongle keys over USB HID or Bluetooth LE HID | Dropped |
| HW-7 | Splitter product | Dropped |
| IOS-3 | Hold-to-talk or tap-to-talk default | Chose hold-to-talk |
| IOS-5 | Request Apple's multicast entitlement | Dropped |
| IOS-7 | Which system surfaces ship first | Dropped |
| AI-8 | Conversation memory | Dropped |
| AI-10 | On-device model tier on iPhone | Dropped |
| SEC-7 | Hub storage encryption | Dropped |
| SEC-9 | High-risk action list and confirmation style | Dropped |
| SEC-10 | Product update mechanism | Dropped |

v2 must restore each as an explicit decision with options, a recommendation and a decide-by point.

## Part D. Targets and criteria that need restating

| v1 item | Problem | Restated in v2 as |
|---|---|---|
| G1 voice 350 ms | Depends on unmeasured speech finalization | Conditional target with decision tree (F-05) |
| G3 99% over 200 trials "including overnight" | Infeasible sample | Stratified test with confidence interval (F-06) |
| Nightly 100 commands and 20 power cycles | Unrealistic in a home | Owner-approved windows, daily cap (F-06) |
| Phase 5: three households without help | Contradicts wiring risk | Software-hub kits (F-15) |
| Definition of done 3: 15 minutes from unboxing | Not credible for the Pi prototype with wiring | Separate targets for software hub and full hub |
| Definition of done 4: 95% succeeded | Unmeasurable for blind actions | Correction-free rate plus verified-success rate (F-12) |
| Phase durations | Single-point estimates | Ranges, critical path, cut lines (F-19) |

## Part E. Findings from Pass B (independent reviewer)

The reviewer read only the brief, v1 and the five audits. It made no web lookups; points it marked as inferred carry the same status as [U] items. Thirteen findings and a list of omissions. Each was checked by the plan author before being accepted.

| ID | Severity | Finding | Overlap with Pass A | Disposition for v2 |
|---|---|---|---|---|
| P-01 | Blocker | An always-attached USB keyboard may hide the on-screen keyboard and with it the keyboard-open events that automatic passthrough and "wait for the text field" depend on. v1 leans to "always attached". Attach on demand loses USB power evidence and adds delay | F-11, rated major there; raised | Accepted. A ten-minute test with any USB keyboard before any Pi work; Phase 0 gated on it; one text channel per session; a third attach option (composite with no keyboard interface until needed); a Bluetooth keyboard link tested as an alternative |
| P-02 | Blocker | CEC wake can change what is on screen. The active-source query is itself a broadcast that may provoke a switch. The Anynet+ decision weighs only network interference, not consoles stealing the input | F-02 | Accepted. Active-source queries are treated as disruptive until the spike clears them; the Anynet+ decision gains the input-stealing criterion |
| P-03 | Blocker | Power evidence is circular: REST stays reachable for about a minute after power-off, and the other signals are unverified, so the sequence can stop on a TV that is off. 198 of 200 supports only about 96% at 95% confidence. The audits' overnight trials need about 40 nights against a 1 to 2 week Phase 0 | F-06 in part | Accepted. Evidence is weighted (REST reachability alone is weak). An independent oracle (metering smart plug) for tests. Measure when the TV's network goes dark and automate cycles just past it, one channel at a time. G3 restated as zero failures in 300 automated wakes plus 20 overnight, gated at release |
| P-04 | Blocker | The hardware gate compares software hub with full hub, both of which need an always-on box, while the brief asks about app-only. The text eval runs on a simulator and cannot differ by mode. "Task success" is undefined and there is no cost side. An ESP32 cannot host the brain, and "runs unchanged" is false: over Wi-Fi the executor is a keystroke injector that needs authentication, provisioning and expiry without a shared clock | New | Accepted. An emulated app-only arm; a 40-task suite on the real TV; a cost side; an executor network security profile specified now and exercised in Phase 2 with brain and executor on different hosts; G6 restated; an early request for Apple's multicast entitlement recommended |
| P-05 | Major | Verify-then-fallback double-fires actions that are not idempotent (two volume steps, two OKs, text twice). With a soundbar, UPnP checks fail and demote a working channel | F-03 in part | Accepted. Every action is classed idempotent or not; non-idempotent actions are retried only on proven delivery failure; demotion only on delivery failure |
| P-06 | Major | The voice target contradicts the only field data. No protocol exists for partial transcripts or audio. Acting early has a prefix problem ("volume twenty" before "five"). The real start state is a locked phone, and system surfaces arrive last with no spike | F-05 in part | Accepted. Early commit only for prefix-safe templates; reserved audio-stream messages; a new spike S7 for locked-phone paths; a budget row for it; one system surface moved into the first release |
| P-07 | Major | The plan cannot express its own examples: no tool opens an app's search, while improvised keys are forbidden. The 8 s deadline is shorter than a cold app launch. App layouts drift with app releases, not firmware. `navigate_menu` has no desired value, so "turn on game mode" may turn it off. "18 of 20" supports only about 68%, and "arbitrary start states" is undefined | New | Accepted. A `search_app` tool backed by per-app recipes; a `value` argument and set/toggle path kinds; path preconditions; app-version stamps; separate planning and execution deadlines; enumerated start states with a larger sample |
| P-08 | Major | Input switching is promised in under a second but has no verified local mechanism | Noted as [U] only | Accepted. A Phase 0 go/no-go for input switching; an extra CEC test; the owner asked whether cloud is acceptable for this one function; the example reworded |
| P-09 | Major | Several targets have no oracle. Exact tool-call match is undefined for multi-step plans and questions | F-12, F-21 | Accepted. A sideloaded key-echo app on the TV as a test instrument [U]; grading by simulated end state with a held-out split; glass-to-glass sampling |
| P-10 | Major | Stuck keys, loud volume and other actors. Expiry exists only in the executor, which the main network channel bypasses | F-08 in part | Accepted. A time-to-live on every app command, enforced in the brain's command lane; refreshed holds; loudness guard; any manual key aborts a sequence |
| P-11 | Major | The firewall rule blocks UPnP event callbacks. "Local only" ignores phone-side speech and never checks addresses. First run shows a code on the TV before the step that enables the CEC it relies on; a USB + IR dongle has no screen. The risk gate is intent-level | F-04 for the last point | Accepted. UPnP by polling, or a listener restricted to the TV's address; local-only forces on-device recognition and checks resolved provider addresses; the capture test includes the phone; first run reordered; pairing without HDMI defined |
| P-12 | Major | Exit criteria contradict the risk table. The LLM spike passes a cloud model at 1.5 s while G2 needs 1.2 s. Nothing says what happens if the WebSocket interface is a no-go on the target TV | F-10, F-15, F-19 | Accepted. Provider gate aligned to 1.0 s; a Phase 0 outcome tree; the ESP32 dev-kit build moved out of the first release; owner inputs requested before Phase 0 |
| P-13 | Minor | Decisions made silently. A Bluetooth keyboard link might remove the Pi 4 splitter | Part C | Accepted, with the Bluetooth link added to the spike |

**Omissions listed by the reviewer, and where v2 puts them:** hub on a switched power strip, boot time, and a TV with no mains (operations); coexistence with the Samsung remote and people without iPhones (behaviour, non-goals); art mode, screensaver and pop-ups swallowing the first key (anchors); the passthrough text model, including autocorrect, non-ASCII and passwords (text entry); apps outside the curated list (app grid); deep links (reserved argument, non-goal); CEC logical-address exhaustion (CEC rules and spike); token failure paths and hub replacement (connection manager, backup); glass-to-glass latency (latency measurement).

**Not adopted as proposed.**

- P-10 suggested that an aborted sequence return to its anchor. Declined: pressing more keys while a person has taken over is worse. The sequence stops; the next path re-anchors.
- P-12 suggested moving system surfaces out of the first release, which conflicts with P-06. Resolved by shipping exactly one, chosen by spike S7.
- P-07 suggested scoring navigation by camera. Human scoring first; the camera stays an open decision.
- P-03's metering plug is adopted as a test instrument. Offering it as an optional product accessory is recorded as an open decision.

**Cheapest falsifying tests** the reviewer proposed for the five assumptions most likely to be false are adopted as "day-one tests" at the start of Phase 0: the speech harness on the owner's phone; a USB keyboard plugged into the TV while a search field is focused; device info and pairing from a laptop; a CEC wake after an evening and an overnight standby with the resulting input noted; UPnP volume set with the real sound system connected.

## Part F. Resolution plan for v2

1. Rewrite the power sequence and CEC rules (F-01, F-02); add the landing policy.
2. Add audio-output awareness to state, probe, routing and tools (F-03).
3. Rewrite the risk section with honest limits and layered mitigations (F-04).
4. Make the voice goal conditional; add the speech decision tree and early-commit rules (F-05); add ducking (F-17).
5. Redesign reliability tests and the definition of done (F-06, F-12, Part D).
6. Define unknown-state behaviour per tool (F-07) and result statuses (F-12).
7. Complete the hub API (F-08) and the Samsung connection manager (F-09).
8. Split the probe into three (F-10); define the per-app text method (F-11).
9. Add resilience, updates, backup and version compatibility (F-13, F-14).
10. Fix the beta design and software-hub pairing (F-15).
11. Add context rules (F-16), WoL ownership (F-18), schedule realism (F-19), cost (F-20), audio eval (F-21), app catalog source (F-22), local-provider transport note (F-23), and the minor items (F-24 to F-28).
12. Restore every dropped decision (Part C) and add a hard-problem traceability table (F-27).
13. Resolve Pass B findings P-01 to P-13 and the listed omissions (Part E): idempotency classes and retry rules; weighted power evidence and an independent oracle; G3, G2 and G6 restated; the emulated app-only arm and a real-TV task suite with a cost side; the executor network security profile; `search_app`, path values and preconditions; an input-switching go/no-go; spike S7 and a locked-phone budget; the Phase 0 outcome tree; owner inputs needed before Phase 0.

## Verdict

v1 was a sound architecture with ten blocker-level problems (six from Pass A, four from Pass B, two of them shared): it could report success on a TV that was off or showing a blank input, promised safety and latency it could not demonstrate, and measured the value of the hardware against the wrong baseline. None requires a different product shape. All are addressed in v2, mostly by weakening claims to what can be verified, adding instruments that make outcomes measurable, and moving the riskiest unknowns to the first days of Phase 0.
