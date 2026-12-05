# Coordinator handoff: remote_tv plan bake-off

Living state file. The coordinator (Claude Code session acting as referee) updates it after
each step. A fresh coordinator rebuilds context from this file and the files it names.

## Project in one paragraph

AI-native phone remote for smart TVs. iPhone app (voice + keyboard) -> hub (Raspberry Pi 4
prototype, later an ESP32-class dongle; split into "brain" and "executor") -> Samsung Tizen
TV via the Samsung network API, HDMI-CEC, USB HID, IR. Cloud AI plus local
OpenAI-compatible models on the owner's RTX PRO 5000 and DGX Spark. iOS first. Full brief:
`docs/plans/BRIEF.md`.

## Owner decisions (binding)

- Two planners work blind, then **always cross-evaluate and score each other's latest
  plan every round** (Neon scores Fable, Fable scores Neon). Nobody scores their own plan.
- Rubric: `docs/plans/RUBRIC.md` (weighted, two decimals, justification per criterion).
- Bar: a plan wins only with a weighted score **strictly above 9.0/10.0**. Otherwise each
  revises its own plan (next version + changelog addressing every defect received) and both are
  re-scored. Max 3 rounds, then escalate to the owner.
- Coordinator = referee only: does not score; audits scorecards for rubric compliance and
  inflation and reports to the owner.
- Context rule: before any scoring round, if an agent's context is above 90% (or unknown),
  write a handoff file and start a fresh terminal of the same agent/model that continues
  from that handoff.
- Coordinator context rule: the coordinator hands off at **above 75%** context (stricter
  than the planners' 90%). Update this file, launch a fresh Claude terminal, point it here,
  and restart any background watchers (they do not survive the handoff).
- No code and no hardware until the owner approves a final plan.

## Agents

| Role | Agent / model | Folder | Terminal |
|---|---|---|---|
| Fable | Claude Code, `claude-fable-5-2`, effort xhigh | `docs/plans/fable/` | `term_6b510cf8-5216-4431-8c7d-12587251c869` (original) |
| Neon | Antigravity, `gemini-4-neon-xhigh` (effort is part of the model name, do not pass --effort) | `docs/plans/neon/` | `term_00a8888c-e76e-4a54-ae34-a3bf4fcead8b` (original, to be retired) |

Launch commands used (Orca CLI, run from `<repo root>`):

```
orca agent launch --agent claude --worktree active --model claude-fable-5-2 --effort xhigh --surface terminal --prompt "<brief>" --json
orca agent launch --agent antigravity --worktree active --model gemini-4-neon-xhigh --surface terminal --prompt "<brief>" --json
```

Message running agents with `orca orchestration send --to <terminal handle> --body-file <file> --json`
(never `terminal send`). Read them with `orca terminal read --terminal <handle> --screen --json`.

## State (update after every step)

- [x] Blind phase: both wrote 5 audits, v1, second audit, v2.
- [x] Neon final v2: `docs/plans/neon/remote_tv_20261204_180014_v2.md`. Neon handoff written:
      `docs/plans/neon/HANDOFF_neon_20261204.md` (context unmeasurable, so handing off to be safe).
- [x] Fable final v2 (finished 18:38): `docs/plans/fable/remote_tv_20261204_180926_v2.md`.
- [x] Fable context 62% at 18:38 (below 90%): no handoff, scores in original terminal.
- [x] Fresh Neon terminal launched from handoff: `term_8fb74e7b-23b3-45ee-aadc-fcdc39059c28`.
      Old Neon terminal `term_00a8888c-…` is retired (idle; do not message it).
- [x] Round 1 sent: Neon via launch prompt; Fable via orchestration mail `msg_da2b5867d27e`.
- [x] Round 1 scores: Fable v2 = 8.23 (by Neon, `neon/cross_eval_round1_20261204_185611.md`);
      Neon v2 = 7.53 (by Fable, `fable/cross_eval_round1_20261204_185333.md`). Math verified.
      Referee notes: Fable's factual-error cap on Neon is slightly harsh (soft errors);
      `hdmi_ignore_cec_init` is contested between them, so both v3s must make it a Phase 0 test.
- [x] Round 2 Step A (revise to v3): `docs/plans/ROUND2_INSTRUCTIONS.md`.
      Fable at 90% context -> handed off (`fable/HANDOFF_fable_20261204.md`); new terminal
      `term_3df6b5ee-bd99-42d6-adf7-ad475155f18c`. Neon handed off again (context unmeasurable,
      handoff appended); new terminal `term_5de3a904-cdd6-4d9c-82ec-4fcfe4166e85`.
      Retired: `term_6b510cf8…` (Fable), `term_00a8888c…` and `term_8fb74e7b…` (Neon).
- [x] v3s done: Fable `fable/remote_tv_20261204_193406_v3.md` (201 KB), Neon
      `neon/remote_tv_20261204_190603_v3.md` (150 KB).
- [x] Step B sent (`docs/plans/ROUND2_SCORING.md`). Fable at 65%, stays in
      `term_3df6b5ee…` (mail `msg_cd1355c8bdf1`). Neon handed off again; new terminal
      `term_9ee20c5d-fe07-49d9-b5a7-c5a9900b7b7a` (`term_5de3a904…` retired).
- [x] Round 2 scores (math verified): Fable v3 = 8.93 (by Neon,
      `neon/cross_eval_round2_20261204_194418.md`); Neon v3 = 8.54 (by Fable,
      `fable/cross_eval_round2_20261204_195014.md`).
- [x] Round 3 (FINAL) Step A sent (`docs/plans/ROUND3_INSTRUCTIONS.md`, no-growth rule).
      Fable at 52%, stays in `term_3df6b5ee…` (mail `msg_14cc1194f5f8`). Neon new terminal
      `term_8b28cf44-0919-4f20-b455-22cae211db9b` (`term_9ee20c5d…` retired).
- [x] v4s done: Fable `fable/remote_tv_20261204_203730_v4.md` (201 KB, no real consolidation);
      Neon `neon/remote_tv_20261204_200248_v4.md` (119 KB, -21%).
- [x] Step B sent (`docs/plans/ROUND3_SCORING.md`). Fable at 29% stays in `term_3df6b5ee…`
      (mail `msg_77159de44ed5`). Neon new terminal `term_160141a5-b639-4c4a-a74f-27cf7b4b8fe6`
      (`term_8b28cf44…` retired).
- [ ] Waiting for `cross_eval_round3_*.md` in both folders. Then: send round 3 Step B (score the other's v4
      into `cross_eval_round3_*.md`), referee, then report to the owner: winner if > 9.00,
      otherwise escalate with both scores and the remaining defects.
- [ ] Referee both `cross_eval_round1_*.md`, report scores to the owner.

## IMPLEMENTATION (owner approved 2026-12-04 ~22:15; deadline: next morning)

- Owner: Claude lanes now use **Opus 5.5** (`claude-opus-5-5`, effort high). Winner: Fable v4
  (Neon scored it 9.21 > 9.00). Fable's round 3 score of Neon v4 was still pending; irrelevant.
- Brief: `docs/impl/IMPLEMENTATION_BRIEF.md`; contracts: `hub/remotetv/interfaces.py`. Git repo
  initialized; coordinator commits (lanes do not). No Xcode on this Mac -> phone web app in
  Safari is the morning path; native iOS code written but not compiled.
- Lanes (terminal handles): tv `term_9a3bf0c5…`, brain `term_f3d30a18…`, exec `term_873e4ea6…`,
  ai `term_583fb166…`, web `term_fedaac7e…`, ios (Antigravity) `term_0bcbdd24…`.
- Next: when all `docs/impl/REPORT_*.md` exist, run the full test suite, launch an integration
  lane (hub + sim + web end to end), fix, commit, write the owner's morning runbook.
- [x] All 6 lanes reported; 224 tests pass; committed `1f651c0`. Lane terminals closed.
- [ ] Integration lane `term_e0bcacf4-5b67-4f51-a333-cfd219317bfa` (Opus 5.5) per
      `docs/impl/INTEGRATION_BRIEF.md`: end-to-end wiring, E2E test, dev_up script, RUNBOOK.md.
      When `docs/impl/REPORT_integration.md` exists: run full tests, run dev_up smoke, commit,
      tell the owner the morning steps (RUNBOOK section A first).
- [x] Published: public repo https://github.com/HRMXGO/remote-tv (owner chose HRMXGO). PR #1 merged
      2026-12-05. History rebuilt before first push (no personal paths; author = HRMXGO noreply).
      gh: active account stays ShinobiTx; HRMXGO commands use `GH_TOKEN=$(gh auth token -u HRMXGO)`.
- [x] AI switched to Inkling-2-Mini (owner: no Anthropic keys). vLLM via `scripts/serve_inkling.sh`
      on the GPU server and DGX Spark over Tailscale; private `hub/config.toml` (gitignored) has their
      Tailscale IPs. Coordinator has no SSH to those hosts (host key verification failed).
- [x] Addendum 01 (gadget + phone brain, iOS + Android) on branch `phone-brain-gadget` (`3bbbae4`).
- [ ] Build brief 2 lanes (Opus 5.5): shared-core `term_015c413c…`, android `term_a62d88bc…`,
      ios `term_2bb0a055…`, dongle `term_45ebcf8a…`. When all `docs/impl2/REPORT_*.md` exist:
      verify builds/tests, commit, push branch with HRMXGO token, PR + merge per owner's flow.
