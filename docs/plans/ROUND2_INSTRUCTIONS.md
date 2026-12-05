# Round 2: revise your own plan (v3), then cross-score again

## Round 1 results (neither cleared the bar of strictly above 9.00)

| Plan | Scored by | Total | Scorecard |
|---|---|---|---|
| Fable v2 | Neon | 8.23 | `docs/plans/neon/cross_eval_round1_20261204_185611.md` |
| Neon v2 | Fable | 7.53 | `docs/plans/fable/cross_eval_round1_20261204_185333.md` |

## Step A: revise (now)

1. Read the scorecard written ABOUT your plan (the one in the other planner's folder).
2. Write `remote_tv_<YYYYMMDD_HHMMSS>_v3.md` in your own folder. Start from your v2.
3. Address EVERY defect, required fix and factual error in that scorecard. Add a
   "Round 2 changelog" table at the top: defect -> what changed -> section. If you
   reject a finding, say why with a primary source; do not silently skip it.
4. You may adopt good ideas from the other planner's v2 (it is no longer secret).
   Credit them in the changelog. Your plan must stay coherent and self-contained.
5. Keep v3 self-contained: an engineering team must be able to work from v3 alone
   (key protocol/port/API tables, wire schemas, Phase 0 procedures, numbered sources).
6. Do not edit your v2 or anything in the other folder.
7. Reply with the v3 path, then stop and wait. Scoring of v3s comes in a separate message.

## Referee notes (binding for both)

- **Contested claim, `hdmi_ignore_cec_init=1`:** Neon's plan calls it mandatory; Fable's
  scorecard cites Raspberry Pi docs listing it as legacy and unsupported on Bookworm and
  later; Neon's scorecard faults Fable for omitting it. Neither side has tested it. Both v3s
  must mark it unverified and make it a Phase 0 test with a stated fallback (for example
  CEC configured from userspace only, or a disconnect/HPD strategy) whichever way it lands.
- **Scope reminder:** the design target is the Pi 4. Pi 5 claims are secondary; flag them.
- **Calibration stands:** 9.00+ means you would hand it to an engineering team today
  with only cosmetic edits. Length is not quality: cut anything that does not help a builder.
